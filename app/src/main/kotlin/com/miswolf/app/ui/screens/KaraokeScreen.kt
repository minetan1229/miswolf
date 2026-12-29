package com.miswolf.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.miswolf.app.karaoke.KaraokeImportValidator
import com.miswolf.app.ui.components.MiswolfCard
import com.miswolf.app.ui.components.MiswolfPrimaryButton
import com.miswolf.app.ui.components.MiswolfSecondaryButton
import com.miswolf.app.ui.components.SongCoverThumbnail
import com.miswolf.app.ui.state.KaraokeUiEvent
import com.miswolf.app.ui.state.KaraokeUiState
import com.miswolf.app.ui.theme.MiswolfTokens
import java.io.File

/**
 * Karaoke song library screen per DESIGN.md §4 and DD-6 §2/§3.
 * Supports SAF audio import (up to 10 min) and displays a flat `LazyColumn` of songs
 * with 1:1 `cover.webp` thumbnails or geometric fallbacks.
 */
@Composable
fun KaraokeScreen(
    state: KaraokeUiState,
    onEvent: (KaraokeUiEvent) -> Unit,
    onOpenSettings: () -> Unit = {},
    coverFileProvider: (String) -> File? = { null },
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize
    val radius = MiswolfTokens.radius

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
                text = "カラオケ",
                style = typography.display,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            IconButton(
                onClick = onOpenSettings,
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

        // Model onboarding / Empty State CTA when no separation model is installed
        if (!state.hasAvailableModel) {
            MiswolfCard(
                modifier = Modifier.padding(horizontal = spacing.screenMargin),
                containerColor = colors.surface,
            ) {
                Text(
                    text = "音源分離モデルが未導入です",
                    style = typography.heading,
                    color = colors.ink,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(modifier = Modifier.height(spacing.xs))
                Text(
                    text = "カラオケ曲を追加するには、MIT / Apache-2.0 準拠の model_manifest.json と ONNX モデルを導入してください。",
                    style = typography.sub,
                    color = colors.inkSecondary,
                )
                Spacer(modifier = Modifier.height(spacing.md))
                MiswolfPrimaryButton(
                    text = if (state.isImportingModel) "モデル検証中..." else "モデルを導入（JSON + ONNX）",
                    enabled = !state.isImportingModel,
                    onClick = { onEvent(KaraokeUiEvent.ClickImportModel) },
                )
            }
        } else {
            // Add song button & duration note
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.screenMargin),
            ) {
                Button(
                    onClick = { onEvent(KaraokeUiEvent.ClickAddSong) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = heights.primaryMin),
                    shape = RoundedCornerShape(radius.pill),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.primary,
                        contentColor = colors.onPrimary,
                    ),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add),
                        contentDescription = null,
                        tint = colors.onPrimary,
                        modifier = Modifier.size(iconSize.md),
                    )
                    Spacer(modifier = Modifier.width(spacing.sm))
                    Text(
                        text = "曲を追加",
                        style = typography.heading,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(spacing.xs))
                Text(
                    text = "最大 10 分までの音声ファイルに対応（導入済みモデル: ${state.installedModels.first().modelId}）",
                    style = typography.sub,
                    color = colors.inkSecondary,
                )
                Spacer(modifier = Modifier.height(spacing.sm))
                MiswolfSecondaryButton(
                    text = if (state.isImportingModel) "モデル検証中..." else "モデルを追加・更新",
                    enabled = !state.isImportingModel,
                    onClick = { onEvent(KaraokeUiEvent.ClickImportModel) },
                )
            }
        }

        // Import error alert card
        val importError = state.importError
        if (importError != null) {
            Spacer(modifier = Modifier.height(spacing.md))
            MiswolfCard(
                modifier = Modifier
                    .padding(horizontal = spacing.screenMargin),
                containerColor = colors.alertBg,
                borderColor = colors.alert,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_warning),
                        contentDescription = null,
                        tint = colors.alert,
                        modifier = Modifier.size(iconSize.md),
                    )
                    Spacer(modifier = Modifier.width(spacing.sm))
                    Text(
                        text = importError,
                        style = typography.body,
                        color = colors.alert,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    IconButton(
                        onClick = { onEvent(KaraokeUiEvent.DismissImportError) },
                        modifier = Modifier.size(heights.touchTargetMin),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = "エラーを閉じる",
                            tint = colors.alert,
                            modifier = Modifier.size(iconSize.md),
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(spacing.sectionGap))

        if (state.songs.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = spacing.screenMargin,
                        end = spacing.screenMargin,
                        bottom = spacing.xxl,
                    ),
            ) {
                Text(
                    text = "追加済みの曲はありません。",
                    style = typography.body,
                    color = colors.inkSecondary,
                )
                Spacer(modifier = Modifier.height(spacing.xs))
                Text(
                    text = "「曲を追加」から端末内の音声ファイルを選択してください。",
                    style = typography.sub,
                    color = colors.inkMuted,
                )
            }
        } else {
            Text(
                text = "ライブラリ",
                style = typography.heading,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(horizontal = spacing.screenMargin)
                    .semantics { heading() },
            )
            Spacer(modifier = Modifier.height(spacing.sm))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = spacing.xxl),
            ) {
                itemsIndexed(
                    items = state.songs,
                    key = { _, song -> song.songId },
                    contentType = { _, _ -> "song_row" },
                ) { index, song ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = heights.standardMin)
                            .clickable(
                                role = Role.Button,
                                onClick = { onEvent(KaraokeUiEvent.ClickSong(song.songId)) },
                            )
                            .padding(
                                horizontal = spacing.screenMargin,
                                vertical = spacing.md,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SongCoverThumbnail(
                            songId = song.songId,
                            coverFile = if (song.hasCoverArt) coverFileProvider(song.songId) else null,
                        )
                        Spacer(modifier = Modifier.width(spacing.md))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = song.title,
                                style = typography.body,
                                color = colors.ink,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(spacing.xs))
                            Text(
                                text = KaraokeImportValidator.formatDurationMs(song.durationMs),
                                style = typography.sub.copy(fontFeatureSettings = "tnum"),
                                color = colors.inkSecondary,
                                maxLines = 1,
                            )
                        }
                        Spacer(modifier = Modifier.width(spacing.sm))
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = colors.inkMuted,
                            modifier = Modifier.size(iconSize.sm),
                        )
                    }
                    if (index < state.songs.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = spacing.screenMargin),
                            thickness = MiswolfTokens.stroke.hairline,
                            color = colors.hairline,
                        )
                    }
                }
            }
        }
    }
}
