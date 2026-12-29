package com.miswolf.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.R
import com.miswolf.app.ui.components.MiswolfCard
import com.miswolf.app.ui.components.MiswolfPrimaryButton
import com.miswolf.app.ui.components.MiswolfSecondaryButton
import com.miswolf.app.ui.state.CalibrationPhase
import com.miswolf.app.ui.state.CalibrationPhaseStatus
import com.miswolf.app.ui.state.CalibrationUiEvent
import com.miswolf.app.ui.state.CalibrationUiState
import com.miswolf.app.ui.theme.MiswolfTokens
import java.util.Locale

private const val ENGINE_SAMPLE_RATE_HZ = 48_000L
private const val SAMPLES_PER_MS = ENGINE_SAMPLE_RATE_HZ / 1000L
private const val MAX_LATENCY_OFFSET_SAMPLES = ENGINE_SAMPLE_RATE_HZ.toFloat()

/**
 * 4-phase microphone & latency calibration modal per DD-6 §2/§3.
 */
@Composable
fun CalibrationModal(
    state: CalibrationUiState,
    onEvent: (CalibrationUiEvent) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.canvas)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenMargin, vertical = spacing.topBreathingSub),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "マイク調整",
                    style = typography.display,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                IconButton(
                    onClick = {
                        onEvent(CalibrationUiEvent.Dismiss)
                    },
                    modifier = Modifier.size(heights.touchTargetMin),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = "閉じる",
                        tint = colors.ink,
                        modifier = Modifier.size(iconSize.lg),
                    )
                }
            }

            Spacer(modifier = Modifier.height(spacing.md))

            if (state.isRouteInvalidated) {
                MiswolfCard(
                    containerColor = colors.alertBg,
                    borderColor = colors.alert,
                ) {
                    Text(
                        text = "音声ルートが変更されました。再計測を推奨します。",
                        style = typography.body,
                        color = colors.alert,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Spacer(modifier = Modifier.height(spacing.md))
            }

            // Metrics card (tnum)
            MiswolfCard(containerColor = colors.surface) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ノイズ床",
                            style = typography.sub,
                            color = colors.inkSecondary,
                        )
                        Text(
                            text = String.format(Locale.ROOT, "%.1f dB", state.noiseFloorDbfs),
                            style = typography.title.copy(fontFeatureSettings = "tnum"),
                            color = colors.ink,
                            maxLines = 1,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "遅延補正",
                            style = typography.sub,
                            color = colors.inkSecondary,
                        )
                        Text(
                            text = String.format(
                                Locale.ROOT,
                                "%.1f ms",
                                state.latencyOffsetSamples / SAMPLES_PER_MS.toDouble(),
                            ),
                            style = typography.title.copy(fontFeatureSettings = "tnum"),
                            color = colors.ink,
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(spacing.lg))

            val isRunning = state.phaseStatus is CalibrationPhaseStatus.Running

            // 4 CalibrationPhase steps (tappable to jump between phases when idle)
            val steps = listOf(
                Triple(CalibrationPhase.SILENCE_NOISE_FLOOR, "1. 無音計測（1秒）", "周囲のノイズ床を確認します。"),
                Triple(CalibrationPhase.LATENCY_LOOPBACK, "2. 遅延計測", "再生と録音のズレを計測します。"),
                Triple(CalibrationPhase.CHEST_BASELINE, "3. 地声基準（任意・3秒）", "楽な声量で単音を伸ばします。"),
                Triple(CalibrationPhase.FALSETTO_BASELINE, "4. 裏声基準（任意・3秒）", "無理のない裏声で単音を伸ばします。"),
            )

            steps.forEach { (phase, title, desc) ->
                val isCurrent = state.currentPhase == phase
                MiswolfCard(
                    modifier = Modifier.semantics {
                        selected = isCurrent
                        stateDescription = if (isCurrent) {
                            phaseStatusText(phase, state.phaseStatus)
                        } else {
                            "未選択"
                        }
                    },
                    containerColor = if (isCurrent) colors.surface else colors.canvas,
                    borderColor = if (isCurrent) colors.brand else colors.border,
                    onClick = if (isRunning) null else { { onEvent(CalibrationUiEvent.SelectPhase(phase)) } },
                ) {
                    Text(
                        text = title,
                        style = typography.heading,
                        color = colors.ink,
                    )
                    Spacer(modifier = Modifier.height(spacing.xs))
                    Text(
                        text = desc,
                        style = typography.sub,
                        color = colors.inkSecondary,
                    )
                    if (isCurrent) {
                        Spacer(modifier = Modifier.height(spacing.xs))
                        Text(
                            text = phaseStatusText(phase, state.phaseStatus),
                            style = typography.sub,
                            color = if (state.phaseStatus is CalibrationPhaseStatus.Error ||
                                state.phaseStatus is CalibrationPhaseStatus.LowSnrFallback
                            ) {
                                colors.alert
                            } else {
                                colors.brand
                            },
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(spacing.sm))
            }

            // Manual latency slider + +/-1ms / +/-5ms precision steppers
            Spacer(modifier = Modifier.height(spacing.sm))
            Text(
                text = "遅延の手動調整",
                style = typography.heading,
                color = colors.ink,
            )
            val latencyMsFormatted = String.format(
                Locale.ROOT,
                "%.1f ミリ秒",
                state.latencyOffsetSamples / SAMPLES_PER_MS.toDouble(),
            )
            Slider(
                value = state.latencyOffsetSamples.toFloat().coerceIn(
                    -MAX_LATENCY_OFFSET_SAMPLES,
                    MAX_LATENCY_OFFSET_SAMPLES,
                ),
                onValueChange = { onEvent(CalibrationUiEvent.UpdateManualLatency(it.toLong())) },
                valueRange = -MAX_LATENCY_OFFSET_SAMPLES..MAX_LATENCY_OFFSET_SAMPLES,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = "遅延の手動調整スライダー"
                        stateDescription = latencyMsFormatted
                    },
            )
            Spacer(modifier = Modifier.height(spacing.xs))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing.xs),
            ) {
                val stepButtons = listOf(
                    Triple("-5ms", -5L * SAMPLES_PER_MS, "遅延補正を5ミリ秒減らす"),
                    Triple("-1ms", -1L * SAMPLES_PER_MS, "遅延補正を1ミリ秒減らす"),
                    Triple("+1ms", 1L * SAMPLES_PER_MS, "遅延補正を1ミリ秒増やす"),
                    Triple("+5ms", 5L * SAMPLES_PER_MS, "遅延補正を5ミリ秒増やす"),
                )
                val heights = MiswolfTokens.heights
                val radius = MiswolfTokens.radius
                val stroke = MiswolfTokens.stroke
                stepButtons.forEach { (label, deltaSamples, a11yDesc) ->
                    OutlinedButton(
                        onClick = {
                            onEvent(
                                CalibrationUiEvent.UpdateManualLatency(
                                    state.latencyOffsetSamples + deltaSamples,
                                ),
                            )
                        },
                        enabled = !isRunning,
                        shape = RoundedCornerShape(radius.control),
                        border = BorderStroke(stroke.hairline, colors.border),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = colors.canvas,
                            contentColor = colors.ink,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(
                                minWidth = heights.touchTargetMin,
                                minHeight = heights.touchTargetMin,
                            )
                            .semantics {
                                contentDescription = a11yDesc
                                stateDescription = latencyMsFormatted
                            },
                    ) {
                        Text(
                            text = label,
                            style = typography.sub.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(spacing.lg))
            MiswolfPrimaryButton(
                text = when (state.phaseStatus) {
                    is CalibrationPhaseStatus.Error,
                    CalibrationPhaseStatus.LowSnrFallback,
                    -> "再試行する"
                    else -> "現在のステップを開始"
                },
                enabled = !isRunning,
                onClick = { onEvent(CalibrationUiEvent.StartPhase(state.currentPhase)) },
            )
            if (state.currentPhase != CalibrationPhase.FALSETTO_BASELINE) {
                Spacer(modifier = Modifier.height(spacing.sm))
                MiswolfSecondaryButton(
                    text = "次のステップへ",
                    enabled = !isRunning,
                    onClick = { onEvent(CalibrationUiEvent.NextPhase) },
                )
            }
            if (state.currentPhase != CalibrationPhase.SILENCE_NOISE_FLOOR) {
                Spacer(modifier = Modifier.height(spacing.sm))
                MiswolfSecondaryButton(
                    text = "スキップ",
                    enabled = !isRunning,
                    onClick = { onEvent(CalibrationUiEvent.SkipOptionalPhase) },
                )
            }
            Spacer(modifier = Modifier.height(spacing.sm))
            MiswolfSecondaryButton(
                text = "設定を適用して閉じる",
                enabled = !isRunning,
                onClick = {
                    onEvent(CalibrationUiEvent.ApplyAndClose)
                },
            )
            Spacer(modifier = Modifier.height(spacing.lg))
        }
    }
}

private fun phaseStatusText(phase: CalibrationPhase, status: CalibrationPhaseStatus): String = when (status) {
    CalibrationPhaseStatus.Idle -> "待機中"
    CalibrationPhaseStatus.Running -> "計測中"
    CalibrationPhaseStatus.Succeeded -> "完了"
    CalibrationPhaseStatus.LowSnrFallback -> when (phase) {
        CalibrationPhase.CHEST_BASELINE,
        CalibrationPhase.FALSETTO_BASELINE,
        -> "有声区間が短いため計測できませんでした。大きく長く発声して再試行するか、スキップしてください。"
        else -> "信号が弱いため自動計測できませんでした。下のスライダーまたは微調整ボタンで手動調整してください。"
    }
    CalibrationPhaseStatus.Skipped -> "スキップ済み"
    is CalibrationPhaseStatus.Error -> "エラー（コード: ${status.code}）"
}
