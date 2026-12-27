package com.miswolf.app.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.R
import com.miswolf.app.diagnostics.MessageKeyResolver
import com.miswolf.app.ui.components.DiagnosisWaveformHolder
import com.miswolf.app.ui.components.DiagnosisWaveformView
import com.miswolf.app.ui.components.MiswolfCard
import com.miswolf.app.ui.components.MiswolfPrimaryButton
import com.miswolf.app.ui.components.MiswolfSecondaryButton
import com.miswolf.app.ui.components.MiswolfTopAppBar
import com.miswolf.app.ui.components.Tier0RejectedCard
import com.miswolf.app.ui.components.illustrationResId
import com.miswolf.app.ui.state.CompareMixPreset
import com.miswolf.app.ui.state.DiagnosisTab
import com.miswolf.app.ui.state.DiagnosisUiEvent
import com.miswolf.app.ui.state.DiagnosisUiState
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.domain.contracts.ExpressionAdviceDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.FindingDto
import com.miswolf.domain.contracts.Tier0Warning
import java.util.Locale

/**
 * Diagnosis screen handling all 5 [DiagnosisUiState] branches per DD-6 §3 & DESIGN.md §4.
 */
@Composable
fun DiagnosisScreen(
    state: DiagnosisUiState,
    onEvent: (DiagnosisUiEvent) -> Unit,
    modifier: Modifier = Modifier,
    waveformHolder: DiagnosisWaveformHolder? = null,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    val resolver = remember { MessageKeyResolver() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        MiswolfTopAppBar(
            title = "診断結果",
            onBack = { onEvent(DiagnosisUiEvent.ClickBack) },
        )

        when (state) {
            is DiagnosisUiState.LoadingSkeleton -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .navigationBarsPadding()
                        .padding(horizontal = spacing.screenMargin, vertical = spacing.xl),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(color = colors.ink)
                    Spacer(modifier = Modifier.height(spacing.md))
                    Text(
                        text = "計測結果を解析しています",
                        style = typography.body,
                        color = colors.inkSecondary,
                    )
                }
            }

            is DiagnosisUiState.RegeneratingRefFeatures -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .navigationBarsPadding()
                        .padding(horizontal = spacing.screenMargin, vertical = spacing.xl),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "基準データを再生成中（${state.progressPct}%）",
                        style = typography.heading,
                        color = colors.ink,
                    )
                    Spacer(modifier = Modifier.height(spacing.md))
                    LinearProgressIndicator(
                        progress = { (state.progressPct.coerceIn(0, 100)) / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(MiswolfTokens.radius.pill)),
                        color = colors.brand,
                        trackColor = colors.border,
                    )
                    Spacer(modifier = Modifier.height(spacing.lg))
                    MiswolfSecondaryButton(
                        text = "キャンセル",
                        onClick = { onEvent(DiagnosisUiEvent.CancelRegeneration) },
                    )
                }
            }

            is DiagnosisUiState.Tier0Rejected -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = spacing.screenMargin, vertical = spacing.md)
                        .navigationBarsPadding(),
                ) {
                    Tier0RejectedCard(
                        reason = state.rejectReason,
                        onRetry = { onEvent(DiagnosisUiEvent.ClickRerecord) },
                        onCalibrate = { onEvent(DiagnosisUiEvent.ClickOpenCalibration) },
                    )
                }
            }

            is DiagnosisUiState.Error -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = spacing.screenMargin, vertical = spacing.md)
                        .navigationBarsPadding(),
                ) {
                    MiswolfCard(
                        containerColor = colors.alertBg,
                        borderColor = colors.alert,
                    ) {
                        Text(
                            text = "エラー（コード: ${state.statusCode}）",
                            style = typography.heading,
                            color = colors.alert,
                        )
                        Spacer(modifier = Modifier.height(spacing.sm))
                        Text(
                            text = state.actionHint,
                            style = typography.body,
                            color = colors.ink,
                        )
                        if (state.canRetry) {
                            Spacer(modifier = Modifier.height(spacing.lg))
                            MiswolfPrimaryButton(
                                text = "再録音する",
                                onClick = { onEvent(DiagnosisUiEvent.ClickRerecord) },
                            )
                        }
                    }
                }
            }

            is DiagnosisUiState.Ready -> {
                DiagnosisReadyContent(
                    state = state,
                    resolver = resolver,
                    onEvent = onEvent,
                    waveformHolder = waveformHolder,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosisReadyContent(
    state: DiagnosisUiState.Ready,
    resolver: MessageKeyResolver,
    onEvent: (DiagnosisUiEvent) -> Unit,
    waveformHolder: DiagnosisWaveformHolder? = null,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize

    val tabs = remember { listOf(DiagnosisTab.COMPARE to "比較", DiagnosisTab.SCORE to "スコア") }
    val selectedTabIndex = tabs.indexOfFirst { it.first == state.selectedTab }.coerceAtLeast(0)

    val priorityExpanded = FindingCategory.PRIORITY in state.expandedSections
    val timbreExpanded = FindingCategory.TIMBRE in state.expandedSections
    val expressionExpanded = FindingCategory.EXPRESSION_ADVICE in state.expandedSections

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding(),
    ) {
        TabRow(
            selectedTabIndex = selectedTabIndex,
            containerColor = colors.canvas,
            contentColor = colors.ink,
        ) {
            tabs.forEach { (tab, label) ->
                Tab(
                    selected = state.selectedTab == tab,
                    onClick = { onEvent(DiagnosisUiEvent.SelectTab(tab)) },
                    text = {
                        Text(
                            text = label,
                            style = typography.heading,
                            maxLines = 1,
                        )
                    },
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.screenMargin, vertical = spacing.lg),
        ) {
            // Tier-0 factual warnings notice card when non-empty
            if (state.tier0Warnings.isNotEmpty()) {
                MiswolfCard(
                    containerColor = colors.alertBg,
                    borderColor = colors.alert,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_warning),
                            contentDescription = null,
                            tint = colors.alert,
                            modifier = Modifier.size(iconSize.md),
                        )
                        Spacer(modifier = Modifier.width(spacing.xs))
                        Text(
                            text = "計測環境に関する注意",
                            style = typography.heading,
                            color = colors.alert,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    Spacer(modifier = Modifier.height(spacing.xs))
                    state.tier0Warnings.forEach { warning ->
                        Text(
                            text = "・${tier0WarningLabel(warning)}",
                            style = typography.sub,
                            color = colors.ink,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(spacing.md))
            }

            when (state.selectedTab) {
                DiagnosisTab.COMPARE -> {
                    // Draw-phase waveform compare strip with tap-to-seek
                    MiswolfCard(containerColor = colors.stageBg) {
                        if (waveformHolder != null) {
                            DiagnosisWaveformView(
                                holder = waveformHolder,
                                hasUserPcm = state.hasUserPcm,
                                onSeekMs = { onEvent(DiagnosisUiEvent.SeekTo(it)) },
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(heights.waveformHeight),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (state.hasUserPcm) "比較波形プレビュー" else "音声データ退避済み",
                                    style = typography.sub,
                                    color = colors.voiceHitLine,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(spacing.md))

                    // CompareMixPreset + L/R split chips using FlowRow for 360dp x 1.3x fontScale
                    val mixLabels = remember {
                        listOf(
                            CompareMixPreset.REF_ONLY to "原曲",
                            CompareMixPreset.BALANCED to "50:50",
                            CompareMixPreset.USER_ONLY to "自分",
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(spacing.md),
                    ) {
                        mixLabels.forEach { (preset, label) ->
                            FilterChip(
                                selected = state.mixPreset == preset,
                                onClick = { onEvent(DiagnosisUiEvent.SelectMixPreset(preset)) },
                                label = {
                                    Text(
                                        text = label,
                                        style = typography.sub,
                                        maxLines = 1,
                                    )
                                },
                                enabled = state.hasUserPcm && state.hasSongAudio,
                                modifier = Modifier.heightIn(min = heights.touchTargetMin),
                            )
                        }
                        FilterChip(
                            selected = state.lrSplit,
                            onClick = { onEvent(DiagnosisUiEvent.ToggleLrSplit) },
                            label = {
                                Text(
                                    text = "L/R 分離",
                                    style = typography.sub,
                                    maxLines = 1,
                                )
                            },
                            enabled = state.hasUserPcm && state.hasSongAudio,
                            modifier = Modifier.heightIn(min = heights.touchTargetMin),
                        )
                    }
                    if (state.hasUserPcm) {
                        Spacer(modifier = Modifier.height(spacing.xs))
                        Text(
                            text = "equal-power 切替・RMS 自動補正有効",
                            style = typography.nav,
                            color = colors.inkMuted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(modifier = Modifier.height(spacing.sectionGap))

                    // Priority findings list (expandable via ToggleSection)
                    ExpandableSectionHeader(
                        title = "優先課題（${state.summary.priorityIssues.size}件）",
                        expanded = priorityExpanded,
                        onClick = { onEvent(DiagnosisUiEvent.ToggleSection(FindingCategory.PRIORITY)) },
                    )
                    if (priorityExpanded) {
                        Spacer(modifier = Modifier.height(spacing.sm))
                        if (state.summary.priorityIssues.isEmpty()) {
                            Text(
                                text = "現時点で優先的に修正が必要な項目は検出されませんでした。",
                                style = typography.body,
                                color = colors.inkSecondary,
                            )
                        } else {
                            state.summary.priorityIssues.forEach { finding ->
                                FindingRowCard(
                                    finding = finding,
                                    message = resolver.resolve(finding.messageKey, finding.params),
                                    categoryLabel = categoryLabel(finding.category),
                                    onClick = { onEvent(DiagnosisUiEvent.OpenFindingDetail(finding)) },
                                )
                                Spacer(modifier = Modifier.height(spacing.sm))
                            }
                        }
                    }
                }

                DiagnosisTab.SCORE -> {
                    // Primary score summary & breakdown
                    val karaoke = state.summary.karaokeMetrics
                    val solo = state.summary.soloMetrics
                    val metricsTitle = if (karaoke != null) "音程一致率" else "安定度"
                    val metricsValue = if (karaoke != null) {
                        String.format(Locale.ROOT, "%.1f%%", karaoke.pitchMatchPct)
                    } else {
                        String.format(Locale.ROOT, "%.1f", solo.pitchStabilityScore)
                    }
                    MiswolfCard(containerColor = colors.surface) {
                        Text(
                            text = metricsTitle,
                            style = typography.sub,
                            color = colors.inkSecondary,
                        )
                        Spacer(modifier = Modifier.height(spacing.xs))
                        Text(
                            text = metricsValue,
                            style = typography.metric,
                            color = colors.ink,
                            maxLines = 1,
                        )
                        Spacer(modifier = Modifier.height(spacing.md))
                        Text(
                            text = String.format(
                                Locale.ROOT,
                                "ダイナミクス: %.1f dB / SNR: %.1f dB / 有声時間: %.1f 秒",
                                solo.dynamicsRangeDb,
                                solo.snrDb,
                                solo.voicedDurationMs / 1000.0,
                            ),
                            style = typography.sub,
                            color = colors.inkSecondary,
                        )
                        if (karaoke != null) {
                            Spacer(modifier = Modifier.height(spacing.xs))
                            Text(
                                text = String.format(
                                    Locale.ROOT,
                                    "リズム誤差平均: %.0f ms / ばらつき(SD): %.0f ms",
                                    karaoke.rhythmErrorMeanMs,
                                    karaoke.rhythmErrorSdMs,
                                ),
                                style = typography.sub,
                                color = colors.inkSecondary,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(spacing.sectionGap))

                    // 第1区分: 優先課題
                    ExpandableSectionHeader(
                        title = "優先課題（${state.summary.priorityIssues.size}件）",
                        expanded = priorityExpanded,
                        onClick = { onEvent(DiagnosisUiEvent.ToggleSection(FindingCategory.PRIORITY)) },
                    )
                    if (priorityExpanded) {
                        Spacer(modifier = Modifier.height(spacing.sm))
                        if (state.summary.priorityIssues.isEmpty()) {
                            Text(
                                text = "現時点で優先的に修正が必要な項目は検出されませんでした。",
                                style = typography.body,
                                color = colors.inkSecondary,
                            )
                        } else {
                            state.summary.priorityIssues.forEach { finding ->
                                FindingRowCard(
                                    finding = finding,
                                    message = resolver.resolve(finding.messageKey, finding.params),
                                    categoryLabel = categoryLabel(finding.category),
                                    onClick = { onEvent(DiagnosisUiEvent.OpenFindingDetail(finding)) },
                                )
                                Spacer(modifier = Modifier.height(spacing.sm))
                            }
                        }
                    }

                    // 第2区分: 個性オプション
                    if (state.summary.timbreOptions.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(spacing.lg))
                        ExpandableSectionHeader(
                            title = "個性オプション（${state.summary.timbreOptions.size}件）",
                            expanded = timbreExpanded,
                            onClick = { onEvent(DiagnosisUiEvent.ToggleSection(FindingCategory.TIMBRE)) },
                        )
                        if (timbreExpanded) {
                            Spacer(modifier = Modifier.height(spacing.sm))
                            state.summary.timbreOptions.forEach { finding ->
                                FindingRowCard(
                                    finding = finding,
                                    message = resolver.resolve(finding.messageKey, finding.params),
                                    categoryLabel = categoryLabel(finding.category),
                                    onClick = { onEvent(DiagnosisUiEvent.OpenFindingDetail(finding)) },
                                )
                                Spacer(modifier = Modifier.height(spacing.sm))
                            }
                        }
                    }

                    // 第3区分: 任意ヒント
                    if (state.summary.expressionAdvice.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(spacing.lg))
                        ExpandableSectionHeader(
                            title = "任意ヒント（${state.summary.expressionAdvice.size}件）",
                            expanded = expressionExpanded,
                            onClick = {
                                onEvent(DiagnosisUiEvent.ToggleSection(FindingCategory.EXPRESSION_ADVICE))
                            },
                        )
                        if (expressionExpanded) {
                            Spacer(modifier = Modifier.height(spacing.sm))
                            state.summary.expressionAdvice.forEach { advice ->
                                ExpressionAdviceRowCard(
                                    advice = advice,
                                    message = resolver.resolve(advice.messageKey, advice.params),
                                )
                                Spacer(modifier = Modifier.height(spacing.sm))
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(spacing.lg))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MiswolfPrimaryButton(
                    text = "もう一度録音",
                    onClick = { onEvent(DiagnosisUiEvent.ClickRerecord) },
                    enabled = state.hasSongAudio || state.summary.songId == null,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { onEvent(DiagnosisUiEvent.TogglePlayPause) },
                    enabled = state.hasUserPcm || state.isPlaying,
                    modifier = Modifier.defaultMinSize(
                        minWidth = heights.touchTargetMin,
                        minHeight = heights.touchTargetMin,
                    ),
                ) {
                    Icon(
                        painter = painterResource(
                            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                        ),
                        contentDescription = if (state.isPlaying) "一時停止" else "再生",
                        tint = if (state.hasUserPcm || state.isPlaying) colors.ink else colors.inkMuted,
                        modifier = Modifier.size(iconSize.lg),
                    )
                }
            }
        }
    }

    val activeFinding = state.activeDetailFinding
    if (activeFinding != null) {
        CorrectionDetailSheet(
            finding = activeFinding,
            isAbLoopPlaying = state.isPlaying,
            resolver = resolver,
            onEvent = onEvent,
            hasUserPcm = state.hasUserPcm,
            hasSongAudio = state.hasSongAudio,
            songId = state.summary.songId,
        )
    }
}

@Composable
private fun ExpandableSectionHeader(
    title: String,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val heights = MiswolfTokens.heights
    val spacing = MiswolfTokens.spacing

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = heights.touchTargetMin)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = spacing.xs),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = typography.heading,
            color = colors.ink,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        Text(
            text = if (expanded) "閉じる" else "開く",
            style = typography.sub,
            color = colors.brand,
            maxLines = 1,
        )
    }
}

@Composable
private fun ExpressionAdviceRowCard(
    advice: ExpressionAdviceDto,
    message: String,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    MiswolfCard(containerColor = colors.surface) {
        Surface(
            shape = RoundedCornerShape(MiswolfTokens.radius.pill),
            color = colors.canvas,
        ) {
            Text(
                text = categoryLabel(advice.category),
                style = typography.nav,
                color = colors.inkSecondary,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = spacing.sm, vertical = spacing.xs),
            )
        }
        Spacer(modifier = Modifier.height(spacing.sm))
        Text(
            text = message,
            style = typography.body,
            color = colors.ink,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FindingRowCard(
    finding: FindingDto,
    message: String,
    categoryLabel: String,
    onClick: () -> Unit,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    MiswolfCard(
        containerColor = if (finding.isVocalSafetyLoad) colors.alertBg else colors.surface,
        borderColor = if (finding.isVocalSafetyLoad) colors.alert else null,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = RoundedCornerShape(MiswolfTokens.radius.pill),
                color = if (finding.isVocalSafetyLoad) colors.alert else colors.canvas,
            ) {
                Text(
                    text = if (finding.isVocalSafetyLoad) "発声安全" else categoryLabel,
                    style = typography.nav,
                    color = if (finding.isVocalSafetyLoad) colors.onPrimary else colors.inkSecondary,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = spacing.sm, vertical = spacing.xs),
                )
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = colors.inkMuted,
                modifier = Modifier.size(MiswolfTokens.iconSize.sm),
            )
        }
        Spacer(modifier = Modifier.height(spacing.sm))
        Text(
            text = message,
            style = typography.body,
            color = colors.ink,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun categoryLabel(category: FindingCategory): String = when (category) {
    FindingCategory.PRIORITY -> "優先課題"
    FindingCategory.TIMBRE -> "個性"
    FindingCategory.EXPRESSION_ADVICE -> "任意ヒント"
}

private fun tier0WarningLabel(warning: Tier0Warning): String = when (warning) {
    Tier0Warning.SYS_HIGH_NOISE -> "周囲のノイズがやや大きめです。"
    Tier0Warning.SYS_BT_MIC -> "Bluetooth マイク接続のため遅延が生じる場合があります。"
    Tier0Warning.SYS_AGC_SUSPECTED -> "自動音量調整（AGC）の影響が検出されました。"
    Tier0Warning.SYS_HPF_SUSPECTED -> "低域カット（HPF）の影響が検出されました。"
    Tier0Warning.SYS_CLIP_WARN -> "一部区間で入力レベルの過大が検出されました。"
    Tier0Warning.SYS_DISCONTINUITY_WARN -> "一部区間で音声の欠落が検出されました。"
    Tier0Warning.SYS_FLOOR_CLAMP_WARN -> "ノイズ床の下限付近で計測されています。"
}

/**
 * Half/Peek modal bottom sheet displaying factual correction guide and 16:9 illustration.
 * Order above the 50% fold: Title -> Vocal Safety Alert (when applicable) ->
 * Next Action (`次に試すこと`) -> A/B Loop & Practice CTAs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CorrectionDetailSheet(
    finding: FindingDto,
    isAbLoopPlaying: Boolean = false,
    resolver: MessageKeyResolver = remember { MessageKeyResolver() },
    onEvent: (DiagnosisUiEvent) -> Unit,
    hasUserPcm: Boolean = true,
    hasSongAudio: Boolean = true,
    songId: String? = null,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val guideCopy = remember(finding.ruleId) { resolver.guideCopyForRule(finding.ruleId) }
    val illusId = remember(finding.ruleId) { resolver.illustrationForRule(finding.ruleId) }
    val resolvedMessage = remember(finding) { resolver.resolve(finding.messageKey, finding.params) }
    val latestIsPlaying by rememberUpdatedState(isAbLoopPlaying)

    DisposableEffect(Unit) {
        onDispose {
            if (latestIsPlaying) {
                onEvent(DiagnosisUiEvent.ToggleAbLoopPlayback)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { onEvent(DiagnosisUiEvent.DismissFindingDetail) },
        sheetState = sheetState,
        containerColor = colors.canvas,
        contentWindowInsets = { WindowInsets.safeDrawing },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenMargin, vertical = spacing.md),
        ) {
            // 1. Title
            Text(
                text = guideCopy.title,
                style = typography.title,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(spacing.sm))

            // 2. Vocal safety alert ABOVE the 50% fold
            if (guideCopy.isVocalSafety && guideCopy.safetyGuide != null) {
                MiswolfCard(
                    containerColor = colors.alertBg,
                    borderColor = colors.alert,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_warning),
                            contentDescription = null,
                            tint = colors.alert,
                            modifier = Modifier.size(MiswolfTokens.iconSize.md),
                        )
                        Spacer(modifier = Modifier.width(spacing.xs))
                        Text(
                            text = "発声の安全ガイド",
                            style = typography.heading,
                            color = colors.alert,
                        )
                    }
                    Spacer(modifier = Modifier.height(spacing.xs))
                    Text(
                        text = guideCopy.safetyGuide,
                        style = typography.body,
                        color = colors.alert,
                    )
                }
                Spacer(modifier = Modifier.height(spacing.md))
            }

            // 3. Next Action (`次に試すこと`) ABOVE the 50% fold
            Text(
                text = "次に試すこと",
                style = typography.heading,
                color = colors.ink,
            )
            Spacer(modifier = Modifier.height(spacing.xs))
            Text(
                text = guideCopy.nextAction,
                style = typography.body,
                color = colors.inkSecondary,
            )

            Spacer(modifier = Modifier.height(spacing.md))

            // 4. A/B Loop & Practice CTAs ABOVE the 50% fold
            MiswolfSecondaryButton(
                text = if (isAbLoopPlaying) "A/B ループを停止" else "A/B ループで聴く",
                onClick = { onEvent(DiagnosisUiEvent.ToggleAbLoopPlayback) },
                enabled = hasUserPcm || isAbLoopPlaying,
            )
            Spacer(modifier = Modifier.height(spacing.sm))
            MiswolfPrimaryButton(
                text = "この課題で再試行",
                onClick = { onEvent(DiagnosisUiEvent.RetryWithFocus(finding)) },
                containerColor = colors.brand,
                enabled = hasSongAudio || songId == null,
            )

            Spacer(modifier = Modifier.height(spacing.lg))

            // 5. 16:9 VectorDrawable illustration
            Image(
                painter = painterResource(illustrationResId(illusId)),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(MiswolfTokens.radius.card)),
            )

            Spacer(modifier = Modifier.height(spacing.md))
            Text(
                text = resolvedMessage,
                style = typography.body,
                color = colors.ink,
            )

            // 6. Timbre choice buttons when category == TIMBRE
            if (finding.category == FindingCategory.TIMBRE) {
                Spacer(modifier = Modifier.height(spacing.lg))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                ) {
                    MiswolfSecondaryButton(
                        text = "そのまま残す",
                        onClick = {
                            onEvent(
                                DiagnosisUiEvent.SelectTimbreChoice(
                                    ruleId = finding.ruleId,
                                    keepAsTrait = true,
                                ),
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                    MiswolfPrimaryButton(
                        text = "調整する",
                        onClick = {
                            onEvent(
                                DiagnosisUiEvent.SelectTimbreChoice(
                                    ruleId = finding.ruleId,
                                    keepAsTrait = false,
                                ),
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(modifier = Modifier.height(spacing.lg))
        }
    }
}
