package com.miswolf.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.R
import com.miswolf.app.ui.canvas.SingCanvas
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.components.MiswolfTopAppBar
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.SingUiEvent
import com.miswolf.app.ui.state.SingUiState
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.theme.MiswolfTokens

/**
 * Focused singing screen with zero bottom tab bar, Draw-phase-only [SingCanvas],
 * lyric strip, and one-handed bottom dock per DESIGN.md §4 and DD-6 §2/§4.
 */
@Composable
fun SingScreen(
    state: SingUiState,
    frameState: SingCanvasFrameState,
    onEvent: (SingUiEvent) -> Unit,
    modifier: Modifier = Modifier,
    onPollFrame: () -> Unit = {},
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize

    var showDiscardDialog by remember { mutableStateOf(false) }

    BackHandler(enabled = state.isRecording) {
        showDiscardDialog = true
    }

    val topTitle = state.songTitle ?: if (state.mode == SingMode.SOLO) "ソロ計測" else "カラオケ"

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas),
    ) {
        MiswolfTopAppBar(
            title = topTitle,
            onBack = {
                if (state.isRecording) {
                    showDiscardDialog = true
                } else {
                    onEvent(SingUiEvent.ClickBack)
                }
            },
            actions = {
                TextButton(
                    onClick = { onEvent(SingUiEvent.CycleOctaveShift) },
                    modifier = Modifier.heightIn(min = heights.touchTargetMin),
                ) {
                    Text(
                        text = "オクターブ ${state.octaveShiftLabel}",
                        style = typography.sub,
                        color = colors.ink,
                        maxLines = 1,
                    )
                }
            },
        )

        // Polite warning banner for BT mic / thermal warnings
        if (state.btMicWarning || state.thermalWarning == ThermalLevel.SEVERE) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.alertBg)
                    .padding(horizontal = spacing.screenMargin, vertical = spacing.sm)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (state.btMicWarning) {
                        "Bluetooth マイク接続中は遅延が大きくなる場合があります。"
                    } else {
                        "発熱を検出しました。描画レートを抑制しています。"
                    },
                    style = typography.sub,
                    color = colors.alert,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (state.btMicWarning) {
                    TextButton(
                        onClick = { onEvent(SingUiEvent.DismissBtMicWarning) },
                        modifier = Modifier.defaultMinSize(
                            minWidth = heights.touchTargetMin,
                            minHeight = heights.touchTargetMin,
                        ),
                    ) {
                        Text(
                            text = "閉じる",
                            style = typography.sub,
                            color = colors.alert,
                        )
                    }
                }
            }
        }

        // Draw-phase-only karaoke stage canvas
        SingCanvas(
            frameState = frameState,
            isActive = state.isRecording,
            thermalLevel = state.thermalWarning,
            onPollFrame = onPollFrame,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .heightIn(min = heights.canvasMinHeight),
        )

        // Lyric strip
        val lyricText = state.currentLyricLine ?: if (state.mode == SingMode.SOLO) {
            "自由な音程で歌って計測します"
        } else {
            ""
        }
        if (lyricText.isNotEmpty()) {
            Text(
                text = lyricText,
                style = typography.lyric,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = spacing.screenMargin,
                        vertical = spacing.md,
                    ),
            )
        } else {
            Spacer(modifier = Modifier.height(spacing.md))
        }

        // One-handed bottom dock
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.canvas)
                .navigationBarsPadding()
                .padding(
                    horizontal = spacing.screenMargin,
                    vertical = spacing.md,
                ),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { onEvent(SingUiEvent.ClickStepBack) },
                modifier = Modifier.size(heights.touchTargetMin),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_replay),
                    contentDescription = "1フレーズ戻る",
                    tint = colors.ink,
                    modifier = Modifier.size(iconSize.lg),
                )
            }

            Surface(
                onClick = { onEvent(SingUiEvent.ToggleRecording) },
                shape = CircleShape,
                color = if (state.isRecording) colors.alert else colors.primary,
                modifier = Modifier
                    .size(heights.recTrigger)
                    .semantics {
                        role = Role.Button
                        contentDescription = if (state.isRecording) "録音を停止" else "録音を開始"
                    },
            ) {
                Row(
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(
                            if (state.isRecording) R.drawable.ic_stop else R.drawable.ic_mic,
                        ),
                        contentDescription = null,
                        tint = colors.onPrimary,
                        modifier = Modifier.size(iconSize.lg),
                    )
                }
            }

            IconButton(
                onClick = { onEvent(SingUiEvent.ToggleAbLoop) },
                modifier = Modifier.size(heights.touchTargetMin),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_loop),
                    contentDescription = if (state.abLoopRangeMs != null) "A/B ループを解除" else "A/B ループ切替",
                    tint = if (state.abLoopRangeMs != null) colors.brand else colors.ink,
                    modifier = Modifier.size(iconSize.lg),
                )
            }
        }
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = {
                Text(
                    text = "録音を破棄して戻りますか？",
                    style = typography.heading,
                    color = colors.ink,
                )
            },
            text = {
                Text(
                    text = "現在の録音データは保存されずに終了します。",
                    style = typography.body,
                    color = colors.inkSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardDialog = false
                        onEvent(SingUiEvent.ConfirmDiscardOnBack)
                    },
                ) {
                    Text(
                        text = "破棄して戻る",
                        style = typography.body,
                        color = colors.alert,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDiscardDialog = false },
                ) {
                    Text(
                        text = "続ける",
                        style = typography.body,
                        color = colors.ink,
                    )
                }
            },
        )
    }
}
