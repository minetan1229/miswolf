package com.miswolf.app.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.app.update.AppUpdateState
import com.miswolf.app.update.UpdateCandidate

@Composable
fun ForceUpdateOverlay(
    state: AppUpdateState,
    onOpenInstallPermissionSettings: () -> Unit,
    onConfirmPendingInstall: () -> Unit,
    onRetry: (UpdateCandidate) -> Unit,
    onOpenManualDownload: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    BackHandler(enabled = true) {
        // Force update cannot be dismissed by back navigation.
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .safeDrawingPadding()
            .padding(horizontal = spacing.screenMargin, vertical = spacing.xxl),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            Text(
                text = "必須アップデート",
                style = typography.display,
                color = colors.ink,
                modifier = Modifier.semantics { heading() },
            )

            when (state) {
                is AppUpdateState.Downloading -> {
                    val pctText = state.progressPercent?.let { "$it%" } ?: "取得中..."
                    Text(
                        text = "v${state.candidate.versionName} をダウンロードしています（$pctText）。",
                        style = typography.body,
                        color = colors.inkSecondary,
                    )
                    if (state.progressPercent != null) {
                        LinearProgressIndicator(
                            progress = { state.progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.brand,
                            trackColor = colors.surface,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.brand,
                            trackColor = colors.surface,
                        )
                    }
                }

                is AppUpdateState.Verifying -> {
                    Text(
                        text = "v${state.candidate.versionName} の署名と整合性を検証しています...",
                        style = typography.body,
                        color = colors.inkSecondary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.brand,
                        trackColor = colors.surface,
                    )
                }

                is AppUpdateState.Installing -> {
                    Text(
                        text = "v${state.candidate.versionName} を適用しています。完了までそのままお待ちください。",
                        style = typography.body,
                        color = colors.inkSecondary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.brand,
                        trackColor = colors.surface,
                    )
                }

                is AppUpdateState.NeedsInstallPermission -> {
                    Text(
                        text = "v${state.candidate.versionName} への自動更新を完了するため、" +
                            "初回のみ「不明なアプリのインストール」を許可してください。許可後に戻ると自動で更新を再開します。",
                        style = typography.body,
                        color = colors.inkSecondary,
                    )
                    Spacer(modifier = Modifier.height(spacing.sm))
                    MiswolfPrimaryButton(
                        text = "許可設定を開く",
                        onClick = onOpenInstallPermissionSettings,
                    )
                }

                is AppUpdateState.AwaitingUserConfirmation -> {
                    Text(
                        text = "この端末では OS の確認画面が必要です。下のボタンから v${state.candidate.versionName} の更新を完了してください。",
                        style = typography.body,
                        color = colors.inkSecondary,
                    )
                    Spacer(modifier = Modifier.height(spacing.sm))
                    MiswolfPrimaryButton(
                        text = "更新を完了する",
                        onClick = onConfirmPendingInstall,
                    )
                }

                is AppUpdateState.Error -> {
                    Text(
                        text = state.message,
                        style = typography.body,
                        color = colors.alert,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                    val retryTarget = state.retryCandidate
                    val manualUrl = state.manualDownloadUrl
                    if (retryTarget != null) {
                        Spacer(modifier = Modifier.height(spacing.sm))
                        MiswolfPrimaryButton(
                            text = "再試行",
                            onClick = { onRetry(retryTarget) },
                        )
                    } else if (manualUrl != null) {
                        Spacer(modifier = Modifier.height(spacing.sm))
                        MiswolfPrimaryButton(
                            text = "GitHub Releases を開く",
                            onClick = { onOpenManualDownload(manualUrl) },
                        )
                    }
                }

                else -> Unit
            }
        }
    }
}
