package com.miswolf.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.R
import com.miswolf.app.storage.AppSettingsSnapshot
import com.miswolf.app.ui.components.MiswolfPrimaryButton
import com.miswolf.app.ui.components.MiswolfSecondaryButton
import com.miswolf.app.ui.state.DeleteTarget
import com.miswolf.app.ui.state.SettingsUiEvent
import com.miswolf.app.ui.state.SettingsUiState
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.app.update.AppUpdateState
import com.miswolf.app.update.UpdateCandidate
import java.util.Locale

private const val BYTES_PER_MIB = 1024.0 * 1024.0
private const val BYTES_PER_GIB = 1024.0 * 1024.0 * 1024.0

/**
 * Settings bottom sheet managing stem separation model selection, cache limit,
 * and separated temp/audio storage deletion per DD-6 §2/§3.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    state: SettingsUiState,
    onEvent: (SettingsUiEvent) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    currentVersionName: String = "",
    updateState: AppUpdateState = AppUpdateState.Idle,
    onCheckForUpdates: () -> Unit = {},
    onStartUpdate: (UpdateCandidate) -> Unit = {},
    onDismissUpdate: () -> Unit = {},
    onOpenInstallPermissionSettings: () -> Unit = {},
    onConfirmPendingInstall: () -> Unit = {},
    onOpenManualDownload: (String) -> Unit = {},
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize
    val scrollState = rememberScrollState()

    LaunchedEffect(state.pendingDeleteTarget) {
        if (state.pendingDeleteTarget != null) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = modifier,
        containerColor = colors.canvas,
        contentWindowInsets = {
            WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(
                    start = spacing.screenMargin,
                    end = spacing.screenMargin,
                    bottom = spacing.xxl,
                ),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "設定",
                    style = typography.display,
                    color = colors.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                )
                Spacer(modifier = Modifier.width(spacing.sm))
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(heights.touchTargetMin),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = "設定を閉じる",
                        tint = colors.ink,
                        modifier = Modifier.size(iconSize.lg),
                    )
                }
            }

            Spacer(modifier = Modifier.height(spacing.lg))

            // Section 1: Separation Model
            Text(
                text = "分離モデル",
                style = typography.heading,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(spacing.sm))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
            ) {
                SettingsRadioRow(
                    title = "umxhq（標準）",
                    description = "RAM 4GB 以上の端末向け。",
                    selected = state.selectedModelId == AppSettingsSnapshot.MODEL_UMXHQ,
                    enabled = true,
                    onClick = { onEvent(SettingsUiEvent.SelectModel(AppSettingsSnapshot.MODEL_UMXHQ)) },
                )
                HorizontalDivider(
                    thickness = MiswolfTokens.stroke.hairline,
                    color = colors.hairline,
                )
                SettingsRadioRow(
                    title = "htdemucs（高精度）",
                    description = if (state.isHtDemucsAvailable) {
                        "RAM 6GB 以上の端末向け。"
                    } else {
                        "この端末では利用できません（RAM 6GB 以上かつモデル配置が必要）。"
                    },
                    selected = state.selectedModelId == AppSettingsSnapshot.MODEL_HTDEMUCS,
                    enabled = state.isHtDemucsAvailable,
                    onClick = { onEvent(SettingsUiEvent.SelectModel(AppSettingsSnapshot.MODEL_HTDEMUCS)) },
                )
            }

            Spacer(modifier = Modifier.height(spacing.sectionGap))

            // Section 2: Cache Limit
            Text(
                text = "キャッシュ上限",
                style = typography.heading,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(spacing.sm))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
            ) {
                SettingsRadioRow(
                    title = "512 MiB",
                    description = "空き容量を抑えて管理します。",
                    selected = state.cacheLimitMib == AppSettingsSnapshot.CACHE_LIMIT_512_MIB,
                    enabled = true,
                    onClick = {
                        onEvent(SettingsUiEvent.SelectCacheLimit(AppSettingsSnapshot.CACHE_LIMIT_512_MIB))
                    },
                )
                HorizontalDivider(
                    thickness = MiswolfTokens.stroke.hairline,
                    color = colors.hairline,
                )
                SettingsRadioRow(
                    title = "1 GiB",
                    description = "より多くの分離済み音源を保持します。",
                    selected = state.cacheLimitMib == AppSettingsSnapshot.CACHE_LIMIT_1024_MIB,
                    enabled = true,
                    onClick = {
                        onEvent(SettingsUiEvent.SelectCacheLimit(AppSettingsSnapshot.CACHE_LIMIT_1024_MIB))
                    },
                )
            }

            Spacer(modifier = Modifier.height(spacing.sectionGap))

            // Section 3: Storage Management
            Text(
                text = "ストレージ管理",
                style = typography.heading,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(spacing.sm))

            StorageMetricRow(label = "合計使用量", bytes = state.usedCacheBytes)
            HorizontalDivider(thickness = MiswolfTokens.stroke.hairline, color = colors.hairline)
            StorageMetricRow(label = "一時ファイル", bytes = state.tempFilesBytes)
            HorizontalDivider(thickness = MiswolfTokens.stroke.hairline, color = colors.hairline)
            StorageMetricRow(label = "分離済み音源", bytes = state.separatedAudioBytes)

            Spacer(modifier = Modifier.height(spacing.lg))

            // Temp files delete action
            MiswolfSecondaryButton(
                text = "一時ファイルを削除",
                enabled = !state.isDeleting,
                onClick = { onEvent(SettingsUiEvent.RequestDelete(DeleteTarget.TEMP_FILES)) },
            )
            Spacer(modifier = Modifier.height(spacing.xs))
            Text(
                text = "分離途中の作業ファイルのみ削除します。分離済みの曲は残ります。",
                style = typography.sub,
                color = colors.inkSecondary,
            )

            Spacer(modifier = Modifier.height(spacing.lg))

            // Separated audio delete action
            MiswolfSecondaryButton(
                text = "分離済み音源を削除",
                enabled = !state.isDeleting,
                onClick = { onEvent(SettingsUiEvent.RequestDelete(DeleteTarget.SEPARATED_AUDIO)) },
            )
            Spacer(modifier = Modifier.height(spacing.xs))
            Text(
                text = "伴奏・参照ボーカルを削除します。曲メタ情報と練習履歴は残ります。",
                style = typography.sub,
                color = colors.inkSecondary,
            )

            // Inline confirmation block (single level — divider + background block, no nested card)
            val pendingTarget = state.pendingDeleteTarget
            if (pendingTarget != null) {
                Spacer(modifier = Modifier.height(spacing.lg))
                HorizontalDivider(
                    thickness = MiswolfTokens.stroke.hairline,
                    color = colors.alert,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.alertBg)
                        .padding(spacing.lg),
                ) {
                    val confirmTitle = when (pendingTarget) {
                        DeleteTarget.TEMP_FILES -> "一時ファイルを削除しますか？"
                        DeleteTarget.SEPARATED_AUDIO -> "分離済み音源を削除しますか？"
                    }
                    val confirmDesc = when (pendingTarget) {
                        DeleteTarget.TEMP_FILES -> "分離途中の作業ファイルのみ削除します。分離済みの曲は残ります。"
                        DeleteTarget.SEPARATED_AUDIO -> "伴奏・参照ボーカルを削除します。曲メタ情報と練習履歴は残ります。"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = null,
                            tint = colors.alert,
                            modifier = Modifier.size(iconSize.md),
                        )
                        Spacer(modifier = Modifier.width(spacing.sm))
                        Text(
                            text = confirmTitle,
                            style = typography.heading,
                            color = colors.alert,
                            modifier = Modifier
                                .weight(1f)
                                .semantics {
                                    heading()
                                    liveRegion = LiveRegionMode.Polite
                                },
                        )
                    }
                    Spacer(modifier = Modifier.height(spacing.xs))
                    Text(
                        text = confirmDesc,
                        style = typography.sub,
                        color = colors.ink,
                    )
                    Spacer(modifier = Modifier.height(spacing.md))
                    MiswolfPrimaryButton(
                        text = if (state.isDeleting) "削除中..." else "削除を実行する",
                        enabled = !state.isDeleting,
                        containerColor = colors.alert,
                        contentColor = colors.onPrimary,
                        onClick = { onEvent(SettingsUiEvent.ConfirmDelete) },
                    )
                    Spacer(modifier = Modifier.height(spacing.sm))
                    MiswolfSecondaryButton(
                        text = "キャンセル",
                        enabled = !state.isDeleting,
                        onClick = { onEvent(SettingsUiEvent.DismissDelete) },
                    )
                }
                HorizontalDivider(
                    thickness = MiswolfTokens.stroke.hairline,
                    color = colors.alert,
                )
            }

            Spacer(modifier = Modifier.height(spacing.sectionGap))

            // Section 4: App Version & Update Check
            Text(
                text = "アプリバージョン",
                style = typography.heading,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(spacing.sm))

            if (currentVersionName.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = heights.standardMin)
                        .padding(vertical = spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "現在のバージョン",
                        style = typography.body,
                        color = colors.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(spacing.sm))
                    Text(
                        text = "v$currentVersionName",
                        style = typography.body.copy(fontFeatureSettings = "tnum"),
                        color = colors.inkSecondary,
                        maxLines = 1,
                    )
                }
                HorizontalDivider(thickness = MiswolfTokens.stroke.hairline, color = colors.hairline)
                Spacer(modifier = Modifier.height(spacing.md))
            }

            val isUpdateBusy = updateState is AppUpdateState.Checking ||
                updateState is AppUpdateState.Downloading ||
                updateState is AppUpdateState.Verifying ||
                updateState is AppUpdateState.Installing ||
                updateState is AppUpdateState.NeedsInstallPermission ||
                updateState is AppUpdateState.AwaitingUserConfirmation

            MiswolfSecondaryButton(
                text = if (updateState is AppUpdateState.Checking) "確認中..." else "最新バージョンを確認",
                enabled = !isUpdateBusy,
                onClick = onCheckForUpdates,
            )

            UpdateStatusSection(
                updateState = updateState,
                onStartUpdate = onStartUpdate,
                onDismissUpdate = onDismissUpdate,
                onOpenInstallPermissionSettings = onOpenInstallPermissionSettings,
                onConfirmPendingInstall = onConfirmPendingInstall,
                onOpenManualDownload = onOpenManualDownload,
            )
        }
    }
}

@Composable
private fun SettingsRadioRow(
    title: String,
    description: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = heights.standardMin)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(vertical = spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
            colors = RadioButtonDefaults.colors(
                selectedColor = colors.brand,
                unselectedColor = colors.inkSecondary,
                disabledSelectedColor = colors.inkMuted,
                disabledUnselectedColor = colors.border,
            ),
        )
        Spacer(modifier = Modifier.width(spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = typography.body,
                color = if (enabled) colors.ink else colors.inkMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(spacing.xs))
            Text(
                text = description,
                style = typography.sub,
                color = if (enabled) colors.inkSecondary else colors.inkMuted,
            )
        }
    }
}

@Composable
private fun StorageMetricRow(
    label: String,
    bytes: Long,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = heights.standardMin)
            .padding(vertical = spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = typography.body,
            color = colors.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(spacing.sm))
        Text(
            text = formatStorageBytes(bytes),
            style = typography.body.copy(fontFeatureSettings = "tnum"),
            color = colors.inkSecondary,
            maxLines = 1,
        )
    }
}

private fun formatStorageBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe >= BYTES_PER_GIB -> String.format(Locale.ROOT, "%.2f GiB", safe / BYTES_PER_GIB)
        safe >= BYTES_PER_MIB -> String.format(Locale.ROOT, "%.1f MiB", safe / BYTES_PER_MIB)
        safe >= 1024L -> String.format(Locale.ROOT, "%.0f KiB", safe / 1024.0)
        else -> "$safe B"
    }
}

@Composable
private fun UpdateStatusSection(
    updateState: AppUpdateState,
    onStartUpdate: (UpdateCandidate) -> Unit,
    onDismissUpdate: () -> Unit,
    onOpenInstallPermissionSettings: () -> Unit,
    onConfirmPendingInstall: () -> Unit,
    onOpenManualDownload: (String) -> Unit,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    when (updateState) {
        AppUpdateState.Idle -> Unit

        is AppUpdateState.Checking -> {
            Spacer(modifier = Modifier.height(spacing.sm))
            Text(
                text = "GitHub Releases で最新バージョンを確認しています...",
                style = typography.sub,
                color = colors.inkSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        is AppUpdateState.UpToDate -> {
            Spacer(modifier = Modifier.height(spacing.sm))
            Text(
                text = "最新バージョンです（v${updateState.currentVersionName}）。",
                style = typography.sub,
                color = colors.inkSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        is AppUpdateState.Available -> {
            val candidate = updateState.candidate
            Spacer(modifier = Modifier.height(spacing.md))
            HorizontalDivider(thickness = MiswolfTokens.stroke.hairline, color = colors.brand)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(spacing.lg),
            ) {
                Text(
                    text = "新しいバージョン v${candidate.versionName} が利用可能です",
                    style = typography.heading,
                    color = colors.ink,
                    modifier = Modifier.semantics {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    },
                )
                if (candidate.releaseNotes.isNotBlank()) {
                    Spacer(modifier = Modifier.height(spacing.xs))
                    Text(
                        text = candidate.releaseNotes,
                        style = typography.sub,
                        color = colors.inkSecondary,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(spacing.md))
                MiswolfPrimaryButton(
                    text = "更新する",
                    onClick = { onStartUpdate(candidate) },
                )
                Spacer(modifier = Modifier.height(spacing.sm))
                MiswolfSecondaryButton(
                    text = "あとで",
                    onClick = onDismissUpdate,
                )
            }
            HorizontalDivider(thickness = MiswolfTokens.stroke.hairline, color = colors.brand)
        }

        is AppUpdateState.Downloading -> {
            val pctText = updateState.progressPercent?.let { "$it%" } ?: "取得中..."
            Spacer(modifier = Modifier.height(spacing.sm))
            Text(
                text = "v${updateState.candidate.versionName} をダウンロード中（$pctText）...",
                style = typography.sub,
                color = colors.inkSecondary,
            )
            Spacer(modifier = Modifier.height(spacing.xs))
            if (updateState.progressPercent != null) {
                LinearProgressIndicator(
                    progress = { updateState.progressPercent / 100f },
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
            Spacer(modifier = Modifier.height(spacing.sm))
            Text(
                text = "ダウンロードした APK を検証しています...",
                style = typography.sub,
                color = colors.inkSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        is AppUpdateState.Installing -> {
            Spacer(modifier = Modifier.height(spacing.sm))
            Text(
                text = "v${updateState.candidate.versionName} を適用しています...",
                style = typography.sub,
                color = colors.inkSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        is AppUpdateState.NeedsInstallPermission -> {
            Spacer(modifier = Modifier.height(spacing.md))
            Text(
                text = "アプリ内から更新するため、初回のみ「不明なアプリのインストール」を許可してください。",
                style = typography.sub,
                color = colors.inkSecondary,
            )
            Spacer(modifier = Modifier.height(spacing.sm))
            MiswolfPrimaryButton(
                text = "許可設定を開く",
                onClick = onOpenInstallPermissionSettings,
            )
        }

        is AppUpdateState.AwaitingUserConfirmation -> {
            Spacer(modifier = Modifier.height(spacing.md))
            Text(
                text = "OS の確認画面から更新を完了してください。",
                style = typography.sub,
                color = colors.inkSecondary,
            )
            Spacer(modifier = Modifier.height(spacing.sm))
            MiswolfPrimaryButton(
                text = "更新を完了する",
                onClick = onConfirmPendingInstall,
            )
        }

        is AppUpdateState.Error -> {
            Spacer(modifier = Modifier.height(spacing.sm))
            Text(
                text = updateState.message,
                style = typography.sub,
                color = colors.alert,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
            )
            val retryTarget = updateState.retryCandidate
            val manualUrl = updateState.manualDownloadUrl
            if (retryTarget != null) {
                Spacer(modifier = Modifier.height(spacing.sm))
                MiswolfSecondaryButton(
                    text = "再試行",
                    onClick = { onStartUpdate(retryTarget) },
                )
            } else if (manualUrl != null) {
                Spacer(modifier = Modifier.height(spacing.sm))
                MiswolfSecondaryButton(
                    text = "GitHub Releases を開く",
                    onClick = { onOpenManualDownload(manualUrl) },
                )
            }
        }
    }
}
