package com.miswolf.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.R
import com.miswolf.app.diagnostics.IllustrationId
import com.miswolf.app.diagnostics.MessageKeyResolver
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.domain.contracts.Tier0RejectReason

/**
 * Maps all 7 DD-6 §5 [IllustrationId] values to `R.drawable.illus_*`.
 */
fun illustrationResId(id: IllustrationId): Int = when (id) {
    IllustrationId.VOCAL_REST -> R.drawable.illus_vocal_rest
    IllustrationId.PITCH_LANDING -> R.drawable.illus_pitch_landing
    IllustrationId.PITCH_REGISTER -> R.drawable.illus_pitch_register
    IllustrationId.TAIL_SUSTAIN -> R.drawable.illus_tail_sustain
    IllustrationId.RHYTHM_POCKET -> R.drawable.illus_rhythm_pocket
    IllustrationId.DYNAMICS_CORE -> R.drawable.illus_dynamics_core
    IllustrationId.EXPRESSION_NUANCE -> R.drawable.illus_expression_nuance
}

/**
 * Persistent 3-tab bottom navigation bar per DESIGN.md §4 (Plan B).
 * Uses icon + label tint contrast only (no active pill capsule).
 */
@Composable
fun MiswolfBottomBar(
    currentTab: Int,
    onSelectTab: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize
    val spacing = MiswolfTokens.spacing

    val tabs = remember {
        listOf(
            Triple(0, "ホーム", R.drawable.ic_home),
            Triple(1, "カラオケ", R.drawable.ic_karaoke),
            Triple(2, "推移", R.drawable.ic_growth),
        )
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = colors.canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            HorizontalDivider(
                thickness = MiswolfTokens.stroke.hairline,
                color = colors.hairline,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = heights.bottomBarHeight),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { (index, label, iconRes) ->
                    val isSelected = currentTab == index
                    val contentColor = if (isSelected) colors.ink else colors.inkMuted
                    val interactionSource = remember { MutableInteractionSource() }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(
                                minWidth = heights.touchTargetMin,
                                minHeight = heights.touchTargetMin,
                            )
                            .semantics {
                                role = Role.Tab
                                selected = isSelected
                            }
                            .clickable(
                                interactionSource = interactionSource,
                                indication = null,
                                role = Role.Tab,
                                onClick = { onSelectTab(index) },
                            )
                            .padding(vertical = spacing.xs),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            painter = painterResource(iconRes),
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(iconSize.md),
                        )
                        Spacer(modifier = Modifier.height(spacing.xs))
                        Text(
                            text = label,
                            style = typography.nav,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Borderless edge-to-edge top app bar using `WindowInsets.safeDrawing` (Top) and breathing clearance
 * per DESIGN.md §1 / DD-6 §1.
 */
@Composable
fun MiswolfTopAppBar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.canvas)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(
                top = spacing.topBreathingSub,
                start = if (onBack != null) spacing.sm else spacing.screenMargin,
                end = spacing.sm,
                bottom = spacing.sm,
            )
            .heightIn(min = heights.standardMin),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.size(heights.touchTargetMin),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_back),
                    contentDescription = "戻る",
                    tint = colors.ink,
                    modifier = Modifier.size(iconSize.lg),
                )
            }
            Spacer(modifier = Modifier.width(spacing.xs))
        }
        Text(
            text = title,
            style = typography.title,
            color = colors.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}

/**
 * Single-level surface card (no nested cards permitted per DESIGN.md §2).
 */
@Composable
fun MiswolfCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MiswolfTokens.colors.surface,
    borderColor: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(MiswolfTokens.radius.card)
    val border = borderColor?.let {
        BorderStroke(MiswolfTokens.stroke.hairline, it)
    }
    val spacing = MiswolfTokens.spacing

    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border,
        ) {
            Column(
                modifier = Modifier.padding(spacing.lg),
                content = content,
            )
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border,
        ) {
            Column(
                modifier = Modifier.padding(spacing.lg),
                content = content,
            )
        }
    }
}

/**
 * Primary pill CTA button (`primaryMin` height, Deep Slate `#1C2B33` default).
 */
@Composable
fun MiswolfPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = MiswolfTokens.colors.primary,
    contentColor: Color = MiswolfTokens.colors.onPrimary,
) {
    val heights = MiswolfTokens.heights
    val radius = MiswolfTokens.radius
    val typography = MiswolfTokens.typography

    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = heights.primaryMin),
        shape = RoundedCornerShape(radius.pill),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = MiswolfTokens.colors.surfaceHover,
            disabledContentColor = MiswolfTokens.colors.inkMuted,
        ),
    ) {
        Text(
            text = text,
            style = typography.heading,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Secondary outlined button (`standardMin` height).
 */
@Composable
fun MiswolfSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MiswolfTokens.colors
    val heights = MiswolfTokens.heights
    val radius = MiswolfTokens.radius
    val typography = MiswolfTokens.typography

    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = heights.standardMin),
        shape = RoundedCornerShape(radius.pill),
        border = BorderStroke(MiswolfTokens.stroke.hairline, colors.border),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = colors.canvas,
            contentColor = colors.ink,
            disabledContentColor = colors.inkMuted,
        ),
    ) {
        Text(
            text = text,
            style = typography.body,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Compact status banner shown while stem separation is running, paused, or thermal-waiting.
 */
@Composable
fun SeparationStatusBanner(
    banner: SeparationBannerState,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    val statusText = when {
        banner.isThermalWaiting || banner.thermalLevel == ThermalLevel.SEVERE ->
            "発熱のため一時待機中（${banner.progressPct}%）"
        banner.isPaused ->
            "分離を一時停止中（${banner.progressPct}%）"
        else ->
            "音源を分離中（${banner.progressPct}%）"
    }

    val isAlert = banner.isThermalWaiting || banner.thermalLevel == ThermalLevel.SEVERE
    val bgColor = if (isAlert) colors.alertBg else colors.surface
    val accentColor = if (isAlert) colors.alert else colors.brand

    MiswolfCard(
        modifier = modifier,
        containerColor = bgColor,
        borderColor = if (isAlert) colors.alert else colors.border,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = banner.title,
                    style = typography.heading,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(spacing.xs))
                Text(
                    text = statusText,
                    style = typography.sub,
                    color = if (isAlert) colors.alert else colors.inkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(modifier = Modifier.height(spacing.sm))
        LinearProgressIndicator(
            progress = { (banner.progressPct.coerceIn(0, 100)) / 100f },
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(MiswolfTokens.radius.pill)),
            color = accentColor,
            trackColor = colors.border,
        )
    }
}

/**
 * Tier-0 rejected card suppressing comparison/retry and showing only factual cause
 * with re-record and calibration actions.
 */
@Composable
fun Tier0RejectedCard(
    reason: Tier0RejectReason,
    onRetry: () -> Unit,
    onCalibrate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val iconSize = MiswolfTokens.iconSize

    val resolver = remember { MessageKeyResolver() }
    val (title, hint) = remember(reason) { resolver.rejectGuidanceForReason(reason) }

    MiswolfCard(
        modifier = modifier,
        containerColor = colors.alertBg,
        borderColor = colors.alert,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = null,
                tint = colors.alert,
                modifier = Modifier.size(iconSize.lg),
            )
            Spacer(modifier = Modifier.width(spacing.sm))
            Text(
                text = title,
                style = typography.heading,
                color = colors.alert,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
        }
        Spacer(modifier = Modifier.height(spacing.sm))
        Text(
            text = hint,
            style = typography.body,
            color = colors.ink,
        )
        Spacer(modifier = Modifier.height(spacing.lg))
        MiswolfPrimaryButton(
            text = "もう一度録音する",
            onClick = onRetry,
        )
        Spacer(modifier = Modifier.height(spacing.sm))
        MiswolfSecondaryButton(
            text = "マイク調整を開く",
            onClick = onCalibrate,
        )
    }
}
