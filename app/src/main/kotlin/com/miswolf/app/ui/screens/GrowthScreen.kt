package com.miswolf.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.ui.components.GrowthTrendChart
import com.miswolf.app.ui.components.MiswolfCard
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.GrowthUiEvent
import com.miswolf.app.ui.state.GrowthUiState
import com.miswolf.app.ui.state.HistoryTakeItem
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.domain.contracts.BaselineSource
import java.util.Locale

private enum class GrowthModeFilter(val label: String) {
    ALL("すべて"),
    KARAOKE("カラオケ"),
    SOLO("ソロ"),
}

/**
 * Growth tab screen displaying historical take trend chart and pinned/filterable
 * take history cards per DESIGN.md §4 and DD-6 §2/§3.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GrowthScreen(
    state: GrowthUiState,
    onEvent: (GrowthUiEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val radius = MiswolfTokens.radius
    val stroke = MiswolfTokens.stroke

    var selectedFilter by rememberSaveable { mutableStateOf(GrowthModeFilter.ALL) }

    val filteredTakes = remember(state.historyTakes, selectedFilter) {
        when (selectedFilter) {
            GrowthModeFilter.ALL -> state.historyTakes
            GrowthModeFilter.KARAOKE -> state.historyTakes.filter { it.mode == SingMode.KARAOKE }
            GrowthModeFilter.SOLO -> state.historyTakes.filter { it.mode == SingMode.SOLO }
        }
    }

    val filteredTrendPoints = remember(state.trendPoints, selectedFilter) {
        when (selectedFilter) {
            GrowthModeFilter.ALL -> state.trendPoints
            GrowthModeFilter.KARAOKE -> state.trendPoints.filter { it.mode == SingMode.KARAOKE }
            GrowthModeFilter.SOLO -> state.trendPoints.filter { it.mode == SingMode.SOLO }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            ),
    ) {
        // Borderless header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = spacing.screenMargin,
                    end = spacing.sm,
                    top = spacing.topBreathingMain,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "推移",
                style = typography.display,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            TextButton(
                onClick = { onEvent(GrowthUiEvent.RefreshHistory) },
                modifier = Modifier.heightIn(min = heights.touchTargetMin),
            ) {
                Text(
                    text = "更新",
                    style = typography.body,
                    color = colors.brand,
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = Modifier.height(spacing.md))

        // Mode filter chips
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.screenMargin)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            GrowthModeFilter.entries.forEach { filter ->
                val isSelected = selectedFilter == filter
                val bgColor = if (isSelected) colors.primary else colors.surface
                val contentColor = if (isSelected) colors.onPrimary else colors.ink
                val borderColor = if (isSelected) colors.primary else colors.border
                Surface(
                    shape = RoundedCornerShape(radius.pill),
                    color = bgColor,
                    border = BorderStroke(stroke.hairline, borderColor),
                    modifier = Modifier
                        .heightIn(min = heights.touchTargetMin)
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = { selectedFilter = filter },
                        ),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = spacing.lg, vertical = spacing.sm),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = filter.label,
                            style = typography.sub.copy(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = contentColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(spacing.md))

        if (filteredTakes.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = spacing.screenMargin,
                        end = spacing.screenMargin,
                        top = spacing.lg,
                        bottom = spacing.xxl,
                    ),
            ) {
                Text(
                    text = "該当する計測履歴はありません。",
                    style = typography.body,
                    color = colors.inkSecondary,
                )
                Spacer(modifier = Modifier.height(spacing.xs))
                Text(
                    text = "ソロまたはカラオケで録音すると、ここにスコアの推移と履歴が表示されます。",
                    style = typography.sub,
                    color = colors.inkMuted,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(
                    start = spacing.screenMargin,
                    end = spacing.screenMargin,
                    top = spacing.xs,
                    bottom = spacing.xxl,
                ),
                verticalArrangement = Arrangement.spacedBy(spacing.md),
            ) {
                item(key = "trend_chart", contentType = "chart") {
                    GrowthTrendChart(points = filteredTrendPoints)
                }

                items(
                    items = filteredTakes,
                    key = { "${it.mode.name}:${it.songId.orEmpty()}:${it.takeId}" },
                    contentType = { "take" },
                ) { item ->
                    HistoryTakeCard(
                        item = item,
                        onSelect = {
                            onEvent(
                                GrowthUiEvent.SelectTake(
                                    takeId = item.takeId,
                                    mode = item.mode,
                                    songId = item.songId,
                                ),
                            )
                        },
                        onTogglePin = {
                            onEvent(GrowthUiEvent.TogglePin(item.takeId))
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoryTakeCard(
    item: HistoryTakeItem,
    onSelect: () -> Unit,
    onTogglePin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val radius = MiswolfTokens.radius
    val stroke = MiswolfTokens.stroke

    val title = item.songTitle ?: if (item.mode == SingMode.SOLO) "ソロ計測" else "カラオケ"
    val modeLabel = if (item.mode == SingMode.KARAOKE) "カラオケ" else "ソロ"
    val scoreText = buildString {
        append(String.format(Locale.ROOT, "%.1f", item.primaryScore))
        if (item.mode == SingMode.KARAOKE) {
            append("%")
        }
    }
    val baselineLabel = when (item.baselineSource) {
        BaselineSource.CALIBRATED -> "校正済み基準"
        BaselineSource.AUTO_INFERRED -> "自動推定基準"
        BaselineSource.FALLBACK -> "標準基準"
    }
    val pcmLabel = if (item.hasPcmAudio) "音声あり" else "音声退避済み（サマリ閲覧可）"

    MiswolfCard(
        modifier = modifier.heightIn(min = heights.standardMin),
        containerColor = colors.surface,
        borderColor = if (item.isPinned) colors.ink else colors.border,
        onClick = onSelect,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = typography.heading,
                    color = colors.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(spacing.xs))
                Text(
                    text = item.createdAtUtc,
                    style = typography.sub.copy(fontFeatureSettings = "tnum"),
                    color = colors.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.width(spacing.sm))
            Surface(
                shape = RoundedCornerShape(radius.pill),
                color = if (item.isPinned) colors.primary else colors.canvas,
                border = BorderStroke(
                    width = stroke.hairline,
                    color = if (item.isPinned) colors.primary else colors.border,
                ),
                modifier = Modifier
                    .defaultMinSize(minWidth = heights.touchTargetMin, minHeight = heights.touchTargetMin)
                    .toggleable(
                        value = item.isPinned,
                        role = Role.Checkbox,
                        onValueChange = { onTogglePin() },
                    )
                    .clearAndSetSemantics {
                        role = Role.Checkbox
                        toggleableState = ToggleableState(item.isPinned)
                        contentDescription = "${title}の固定"
                    },
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = spacing.md, vertical = spacing.xs),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (item.isPinned) "固定中" else "固定",
                        style = typography.sub.copy(
                            fontWeight = if (item.isPinned) FontWeight.Bold else FontWeight.Normal,
                        ),
                        color = if (item.isPinned) colors.onPrimary else colors.ink,
                        maxLines = 1,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(spacing.sm))

        Text(
            text = scoreText,
            style = typography.metric,
            color = colors.ink,
            maxLines = 1,
        )

        Spacer(modifier = Modifier.height(spacing.sm))

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            verticalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            Text(
                text = modeLabel,
                style = typography.sub,
                color = colors.inkSecondary,
                maxLines = 1,
            )
            Text(
                text = baselineLabel,
                style = typography.sub,
                color = colors.inkSecondary,
                maxLines = 1,
            )
            Text(
                text = pcmLabel,
                style = typography.sub,
                color = if (item.hasPcmAudio) colors.inkSecondary else colors.inkMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
