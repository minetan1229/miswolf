package com.miswolf.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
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
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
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
    onPickLrcFile: (() -> Unit)? = null,
    showDiscardDialog: Boolean = false,
    onDismissDiscardDialog: () -> Unit = {},
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize
    val stroke = MiswolfTokens.stroke

    var localShowDiscardDialog by remember { mutableStateOf(false) }
    val discardDialogVisible = localShowDiscardDialog || showDiscardDialog
    val dismissDiscardDialog = {
        localShowDiscardDialog = false
        onDismissDiscardDialog()
    }

    BackHandler(enabled = state.isRecording) {
        localShowDiscardDialog = true
    }

    val topTitle = state.songTitle ?: if (state.mode == SingMode.SOLO) "ソロ計測" else "カラオケ"

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        MiswolfTopAppBar(
            title = topTitle,
            onBack = {
                if (state.isRecording) {
                    localShowDiscardDialog = true
                } else {
                    onEvent(SingUiEvent.ClickBack)
                }
            },
            actions = {
                if (state.mode == SingMode.KARAOKE && onPickLrcFile != null) {
                    TextButton(
                        onClick = onPickLrcFile,
                        modifier = Modifier.heightIn(min = heights.touchTargetMin),
                    ) {
                        Text(
                            text = "歌詞",
                            style = typography.sub,
                            color = colors.ink,
                            maxLines = 1,
                        )
                    }
                }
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

        // Compact focus-target strip when retrying a diagnosis finding
        if (state.focusBannerRuleId != null) {
            val loopRange = state.abLoopRangeMs
            val focusText = if (loopRange != null && loopRange.second > loopRange.first) {
                val startSec = loopRange.first / 1000.0
                val endSec = loopRange.second / 1000.0
                String.format(
                    java.util.Locale.ROOT,
                    "再試行フォーカス中（%.1fs - %.1fs）",
                    startSec,
                    endSec,
                )
            } else {
                "再試行フォーカス中"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(horizontal = spacing.screenMargin, vertical = spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = focusText,
                    style = typography.sub,
                    color = colors.inkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
                TextButton(
                    onClick = { onEvent(SingUiEvent.ClearAbLoop) },
                    modifier = Modifier.heightIn(min = heights.touchTargetMin),
                ) {
                    Text(
                        text = "解除",
                        style = typography.sub,
                        color = colors.brand,
                        maxLines = 1,
                    )
                }
            }
        }

        // Draw-phase-only karaoke stage canvas
        SingCanvas(
            frameState = frameState,
            isActive = state.isRecording,
            thermalLevel = state.thermalWarning,
            onPollFrame = onPollFrame,
            showNuanceMarkers = state.showNuanceMarkers,
            isKaraokeMode = state.mode == SingMode.KARAOKE,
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

            val abLoopActive = state.abLoopRangeMs != null
            IconButton(
                onClick = { onEvent(SingUiEvent.ToggleAbLoop) },
                modifier = Modifier
                    .size(heights.touchTargetMin)
                    .then(
                        if (abLoopActive) {
                            Modifier
                                .background(colors.surface, CircleShape)
                                .border(stroke.standard, colors.brand, CircleShape)
                        } else {
                            Modifier
                        },
                    )
                    .semantics {
                        role = Role.Checkbox
                        toggleableState = ToggleableState(abLoopActive)
                    },
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_loop),
                    contentDescription = if (abLoopActive) "A/B ループを解除" else "A/B ループ切替",
                    tint = if (abLoopActive) colors.brand else colors.ink,
                    modifier = Modifier.size(iconSize.lg),
                )
            }

            if (state.mode == SingMode.KARAOKE) {
                val nuanceActive = state.showNuanceMarkers
                IconButton(
                    onClick = { onEvent(SingUiEvent.ToggleNuanceMarkers) },
                    modifier = Modifier
                        .size(heights.touchTargetMin)
                        .then(
                            if (nuanceActive) {
                                Modifier
                                    .background(colors.surface, CircleShape)
                                    .border(stroke.standard, colors.brand, CircleShape)
                            } else {
                                Modifier
                            },
                        )
                        .semantics {
                            role = Role.Checkbox
                            toggleableState = ToggleableState(nuanceActive)
                        },
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tune),
                        contentDescription = if (nuanceActive) {
                            "ニュアンスマーカーを非表示"
                        } else {
                            "ニュアンスマーカーを表示"
                        },
                        tint = if (nuanceActive) colors.brand else colors.inkMuted,
                        modifier = Modifier.size(iconSize.lg),
                    )
                }
            }
        }
    }

    if (discardDialogVisible) {
        AlertDialog(
            onDismissRequest = dismissDiscardDialog,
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
                        dismissDiscardDialog()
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
                    onClick = dismissDiscardDialog,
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
