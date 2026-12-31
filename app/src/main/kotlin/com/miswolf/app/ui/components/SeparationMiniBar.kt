package com.miswolf.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.R
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.SeparationMiniBarAction
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.theme.MiswolfTokens

/**
 * Persistent separation progress mini-bar stacked directly above the bottom navigation bar
 * per DD-6 §2. Disables resume when `thermalLevel == SEVERE` or `isThermalWaiting`.
 */
@Composable
fun SeparationMiniBar(
    banner: SeparationBannerState,
    onAction: (SeparationMiniBarAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize

    val isThermalBlocked = banner.thermalLevel == ThermalLevel.MODERATE || banner.thermalLevel == ThermalLevel.SEVERE || banner.isThermalWaiting
    val clampedProgress = banner.progressPct.coerceIn(0, 100)
    val bgColor = if (isThermalBlocked) colors.alertBg else colors.surface
    val accentColor = if (isThermalBlocked) colors.alert else colors.brand

    val statusText = when {
        isThermalBlocked -> "端末温度の低下待ち（再開できません）"
        banner.isPaused -> "一時停止中"
        else -> "分離中"
    }

    val toggleAction = if (banner.isPaused) {
        SeparationMiniBarAction.RESUME
    } else {
        SeparationMiniBarAction.PAUSE
    }
    val toggleIcon = if (banner.isPaused) R.drawable.ic_play else R.drawable.ic_pause
    val toggleContentDescription = if (banner.isPaused) "分離を再開" else "分離を一時停止"
    val toggleEnabled = if (banner.isPaused) !isThermalBlocked else true

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = bgColor,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = MiswolfTokens.stroke.hairline,
                color = if (isThermalBlocked) colors.alert else colors.hairline,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                    )
                    .padding(
                        start = spacing.screenMargin,
                        end = spacing.sm,
                        top = spacing.sm,
                        bottom = spacing.sm,
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = banner.title,
                                style = typography.heading,
                                color = colors.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(modifier = Modifier.width(spacing.sm))
                            Text(
                                text = "$clampedProgress%",
                                style = typography.sub.copy(fontFeatureSettings = "tnum"),
                                color = accentColor,
                                maxLines = 1,
                            )
                        }
                        Spacer(modifier = Modifier.height(spacing.xs))
                        Text(
                            text = statusText,
                            style = typography.sub,
                            color = if (isThermalBlocked) colors.alert else colors.inkSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics {
                                if (isThermalBlocked) {
                                    liveRegion = LiveRegionMode.Polite
                                }
                            },
                        )
                    }

                    Spacer(modifier = Modifier.width(spacing.xs))

                    IconButton(
                        onClick = { onAction(toggleAction) },
                        enabled = toggleEnabled,
                        modifier = Modifier.size(heights.touchTargetMin),
                    ) {
                        Icon(
                            painter = painterResource(toggleIcon),
                            contentDescription = toggleContentDescription,
                            tint = if (toggleEnabled) colors.ink else colors.inkMuted,
                            modifier = Modifier.size(iconSize.md),
                        )
                    }

                    IconButton(
                        onClick = { onAction(SeparationMiniBarAction.CANCEL) },
                        modifier = Modifier.size(heights.touchTargetMin),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = "分離をキャンセル",
                            tint = colors.inkSecondary,
                            modifier = Modifier.size(iconSize.md),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(spacing.xs))

                LinearProgressIndicator(
                    progress = { clampedProgress / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = spacing.md)
                        .clip(RoundedCornerShape(MiswolfTokens.radius.pill)),
                    color = accentColor,
                    trackColor = colors.border,
                )
            }
        }
    }
}
