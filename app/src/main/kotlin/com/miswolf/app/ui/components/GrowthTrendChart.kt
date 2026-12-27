package com.miswolf.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.GrowthTrendPoint
import com.miswolf.app.ui.theme.MiswolfTokens
import java.util.Locale

private const val MAX_RENDER_POINTS = 120

/**
 * CVD-safe score trend chart displaying chronological Karaoke (filled circle) and
 * Solo (stroked diamond) measurements. All `Path`, `Stroke`, and geometry
 * allocations occur strictly inside `drawWithCache`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GrowthTrendChart(
    points: List<GrowthTrendPoint>,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val stroke = MiswolfTokens.stroke

    val latestPoint = points.lastOrNull()
    val formattedLatest = latestPoint?.let { point ->
        val num = String.format(Locale.ROOT, "%.1f", point.score.coerceIn(0.0, 100.0))
        if (point.mode == SingMode.KARAOKE) "$num%" else num
    }

    MiswolfCard(
        modifier = modifier,
        containerColor = colors.surface,
        borderColor = colors.border,
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "スコア推移",
                style = typography.heading,
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            if (formattedLatest != null) {
                Spacer(modifier = Modifier.width(spacing.sm))
                Text(
                    text = formattedLatest,
                    style = typography.metric,
                    color = colors.ink,
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = Modifier.height(spacing.sm))

        // CVD legend row (shape + color)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(spacing.lg),
            verticalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(
                    modifier = Modifier
                        .size(spacing.md)
                        .drawWithCache {
                            val radius = size.minDimension * 0.35f
                            val fillColor = colors.brand
                            val centerOffset = Offset(size.width / 2f, size.height / 2f)
                            onDrawBehind {
                                drawCircle(
                                    color = fillColor,
                                    radius = radius,
                                    center = centerOffset,
                                )
                            }
                        },
                )
                Spacer(modifier = Modifier.width(spacing.xs))
                Text(
                    text = "カラオケ（一致率）",
                    style = typography.sub,
                    color = colors.inkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(
                    modifier = Modifier
                        .size(spacing.md)
                        .drawWithCache {
                            val half = size.minDimension * 0.35f
                            val cx = size.width / 2f
                            val cy = size.height / 2f
                            val strokeStyle = Stroke(width = stroke.standard.toPx())
                            val diamondColor = colors.ink
                            val diamond = Path().apply {
                                moveTo(cx, cy - half)
                                lineTo(cx + half, cy)
                                lineTo(cx, cy + half)
                                lineTo(cx - half, cy)
                                close()
                            }
                            onDrawBehind {
                                drawPath(
                                    path = diamond,
                                    color = diamondColor,
                                    style = strokeStyle,
                                )
                            }
                        },
                )
                Spacer(modifier = Modifier.width(spacing.xs))
                Text(
                    text = "ソロ（安定度）",
                    style = typography.sub,
                    color = colors.inkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(modifier = Modifier.height(spacing.md))

        if (points.isEmpty()) {
            Text(
                text = "計測データが増えると推移が表示されます。",
                style = typography.body,
                color = colors.inkSecondary,
            )
        } else {
            val latestModeLabel = if (latestPoint?.mode == SingMode.KARAOKE) "カラオケ 一致率" else "ソロ 安定度"
            val chartDescription = "スコア推移グラフ、${points.size}件、最新 $latestModeLabel ${formattedLatest.orEmpty()}"
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(heights.waveformHeight)
                    .semantics {
                        contentDescription = chartDescription
                    }
                    .drawWithCache {
                        val gridStrokePx = stroke.hairline.toPx()
                        val lineStrokePx = stroke.standard.toPx()
                        val markerStrokePx = stroke.standard.toPx()
                        val markerRadiusPx = stroke.markerTriangle.toPx()

                        val lineStyle = Stroke(
                            width = lineStrokePx,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        )
                        val diamondStrokeStyle = Stroke(
                            width = markerStrokePx,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        )

                        val gridColor = colors.border
                        val lineColor = colors.inkSecondary
                        val karaokeColor = colors.brand
                        val soloColor = colors.ink
                        val surfaceBg = colors.surface

                        val horizontalPad = markerRadiusPx * 2f
                        val verticalPad = markerRadiusPx * 2f
                        val plotWidth = (size.width - horizontalPad * 2f).coerceAtLeast(1f)
                        val plotHeight = (size.height - verticalPad * 2f).coerceAtLeast(1f)

                        val yTop = verticalPad
                        val yMid = verticalPad + plotHeight * 0.5f
                        val yBottom = verticalPad + plotHeight

                        val renderPoints = if (points.size <= MAX_RENDER_POINTS) {
                            points
                        } else {
                            val lastIdx = points.lastIndex
                            List(MAX_RENDER_POINTS) { slot ->
                                val srcIdx = ((slot.toLong() * lastIdx) / (MAX_RENDER_POINTS - 1)).toInt()
                                points[srcIdx]
                            }
                        }

                        val linePath = Path()
                        val karaokeDotsPath = Path()
                        val diamondPath = Path()

                        var hasKaraoke = false
                        var hasSolo = false

                        renderPoints.forEachIndexed { index, point ->
                            val x = if (renderPoints.size == 1) {
                                horizontalPad + plotWidth / 2f
                            } else {
                                horizontalPad + (index.toFloat() / (renderPoints.size - 1).toFloat()) * plotWidth
                            }
                            val clamped = point.score.toFloat().coerceIn(0f, 100f)
                            val y = verticalPad + plotHeight * (1f - clamped / 100f)

                            if (index == 0) {
                                linePath.moveTo(x, y)
                            } else {
                                linePath.lineTo(x, y)
                            }

                            if (point.mode == SingMode.KARAOKE) {
                                karaokeDotsPath.addOval(
                                    Rect(
                                        left = x - markerRadiusPx,
                                        top = y - markerRadiusPx,
                                        right = x + markerRadiusPx,
                                        bottom = y + markerRadiusPx,
                                    ),
                                )
                                hasKaraoke = true
                            } else {
                                diamondPath.moveTo(x, y - markerRadiusPx)
                                diamondPath.lineTo(x + markerRadiusPx, y)
                                diamondPath.lineTo(x, y + markerRadiusPx)
                                diamondPath.lineTo(x - markerRadiusPx, y)
                                diamondPath.close()
                                hasSolo = true
                            }
                        }

                        val leftX = 0f
                        val rightX = size.width

                        onDrawBehind {
                            // 100%, 50%, 0% horizontal grid hairlines
                            drawLine(
                                color = gridColor,
                                start = Offset(leftX, yTop),
                                end = Offset(rightX, yTop),
                                strokeWidth = gridStrokePx,
                            )
                            drawLine(
                                color = gridColor,
                                start = Offset(leftX, yMid),
                                end = Offset(rightX, yMid),
                                strokeWidth = gridStrokePx,
                            )
                            drawLine(
                                color = gridColor,
                                start = Offset(leftX, yBottom),
                                end = Offset(rightX, yBottom),
                                strokeWidth = gridStrokePx,
                            )

                            // Trend polyline
                            if (renderPoints.size > 1) {
                                drawPath(
                                    path = linePath,
                                    color = lineColor,
                                    style = lineStyle,
                                )
                            }

                            // Karaoke filled circle markers (single batched drawPath call)
                            if (hasKaraoke) {
                                drawPath(
                                    path = karaokeDotsPath,
                                    color = karaokeColor,
                                )
                            }

                            // Solo stroked diamond markers (fill with card surface to mask line underneath)
                            if (hasSolo) {
                                drawPath(
                                    path = diamondPath,
                                    color = surfaceBg,
                                )
                                drawPath(
                                    path = diamondPath,
                                    color = soloColor,
                                    style = diamondStrokeStyle,
                                )
                            }
                        }
                    },
            )
        }
    }
}
