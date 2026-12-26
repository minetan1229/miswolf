package com.miswolf.app.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import com.miswolf.app.ui.theme.MiswolfTokens

private const val MAX_BITMAP_BYTES = 2 * 1024 * 1024

/**
 * High-frequency waveform rendering state holder kept strictly outside Compose `StateFlow`
 * so playhead updates only trigger Draw-phase invalidations (0 recompositions/s).
 */
class DiagnosisWaveformHolder {
    val waveformBitmap: MutableState<ImageBitmap?> = mutableStateOf(null)
    val playheadMs: MutableLongState = mutableLongStateOf(0L)
    val totalDurationMs: MutableLongState = mutableLongStateOf(1L)
    val loopRangeMs: MutableState<Pair<Long, Long>?> = mutableStateOf(null)

    fun clear() {
        waveformBitmap.value = null
        playheadMs.longValue = 0L
        totalDurationMs.longValue = 1L
        loopRangeMs.value = null
    }
}

/**
 * Renders normalized peak amplitudes `[0f, 1f]` into an `ARGB_8888` [ImageBitmap]
 * (`1024 x 128` = `512 KiB <= 2 MiB`) via a direct pixel buffer for zero Canvas/Paint GC churn.
 */
fun generateWaveformImageBitmap(
    peaks: FloatArray,
    width: Int = 1024,
    height: Int = 128,
    barColorArgb: Int,
    bgColorArgb: Int,
): ImageBitmap {
    val safeW = width.coerceAtLeast(1)
    val safeH = height.coerceAtLeast(1)
    require(safeW.toLong() * safeH.toLong() * 4L <= MAX_BITMAP_BYTES) {
        "Waveform bitmap exceeds $MAX_BITMAP_BYTES bytes"
    }
    val pixels = IntArray(safeW * safeH)
    pixels.fill(bgColorArgb)

    if (peaks.isNotEmpty()) {
        val centerY = safeH / 2
        val maxHalfBar = ((safeH - 2) / 2).coerceAtLeast(1)
        val total = peaks.size
        for (x in 0 until safeW) {
            val peakIdx = ((x.toLong() * total) / safeW).toInt().coerceIn(0, total - 1)
            val rawPeak = peaks[peakIdx]
            val clamped = if (rawPeak.isFinite()) rawPeak.coerceIn(0.0f, 1.0f) else 0.0f
            val halfBar = if (clamped > 0.0f) {
                (clamped * maxHalfBar).toInt().coerceIn(1, maxHalfBar)
            } else {
                0
            }
            val topY = (centerY - halfBar).coerceIn(0, safeH - 1)
            val bottomY = (centerY + halfBar).coerceIn(0, safeH - 1)
            for (y in topY..bottomY) {
                pixels[y * safeW + x] = barColorArgb
            }
        }
    }

    val bitmap = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
    bitmap.setPixels(pixels, 0, safeW, 0, 0, safeW, safeH)
    return bitmap.asImageBitmap()
}

/**
 * Draw-phase-only waveform viewer with tap-to-seek and optional A/B loop overlay.
 *
 * Playhead and bitmap are read inside `onDrawBehind` so playhead motion causes 0 recompositions.
 */
@Composable
fun DiagnosisWaveformView(
    holder: DiagnosisWaveformHolder,
    hasUserPcm: Boolean,
    onSeekMs: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val heights = MiswolfTokens.heights
    val stroke = MiswolfTokens.stroke

    val currentOnSeekMs by rememberUpdatedState(onSeekMs)

    val isBitmapMissing by remember(holder) {
        derivedStateOf { holder.waveformBitmap.value == null }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(heights.waveformHeight)
            .semantics {
                contentDescription = "比較波形ビュー"
                if (hasUserPcm) {
                    customActions = listOf(
                        CustomAccessibilityAction("10%戻る") {
                            val duration = holder.totalDurationMs.longValue.coerceAtLeast(1L)
                            val step = (duration / 10L).coerceAtLeast(1L)
                            val targetMs = (holder.playheadMs.longValue - step).coerceIn(0L, duration)
                            holder.playheadMs.longValue = targetMs
                            currentOnSeekMs(targetMs)
                            true
                        },
                        CustomAccessibilityAction("10%進む") {
                            val duration = holder.totalDurationMs.longValue.coerceAtLeast(1L)
                            val step = (duration / 10L).coerceAtLeast(1L)
                            val targetMs = (holder.playheadMs.longValue + step).coerceIn(0L, duration)
                            holder.playheadMs.longValue = targetMs
                            currentOnSeekMs(targetMs)
                            true
                        },
                    )
                }
            }
            .pointerInput(hasUserPcm, holder) {
                if (!hasUserPcm) return@pointerInput
                detectTapGestures { offset ->
                    val w = size.width.toFloat()
                    if (w <= 0f) return@detectTapGestures
                    val duration = holder.totalDurationMs.longValue.coerceAtLeast(1L)
                    val fraction = (offset.x / w).coerceIn(0f, 1f)
                    val targetMs = (fraction * duration.toFloat()).toLong().coerceIn(0L, duration)
                    holder.playheadMs.longValue = targetMs
                    currentOnSeekMs(targetMs)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val widthPx = size.width
                    val heightPx = size.height
                    val dstSize = IntSize(
                        width = widthPx.toInt().coerceAtLeast(1),
                        height = heightPx.toInt().coerceAtLeast(1),
                    )
                    val playheadStrokePx = stroke.standard.toPx()
                    val loopBandColor = Color(
                        red = colors.brand.red,
                        green = colors.brand.green,
                        blue = colors.brand.blue,
                        alpha = 0.24f,
                    )
                    val loopEdgeColor = Color(
                        red = colors.brand.red,
                        green = colors.brand.green,
                        blue = colors.brand.blue,
                        alpha = 0.72f,
                    )
                    val playheadColor = colors.karaokeHit
                    val bgColor = colors.stageBg

                    onDrawBehind {
                        drawRect(color = bgColor)

                        val bitmap = holder.waveformBitmap.value
                        if (hasUserPcm && bitmap != null) {
                            drawImage(
                                image = bitmap,
                                dstSize = dstSize,
                            )
                        }

                        val totalMs = holder.totalDurationMs.longValue.coerceAtLeast(1L).toFloat()
                        val loopRange = holder.loopRangeMs.value
                        if (hasUserPcm && loopRange != null && loopRange.second > loopRange.first) {
                            val startX = ((loopRange.first.coerceAtLeast(0L).toFloat() / totalMs) * widthPx)
                                .coerceIn(0f, widthPx)
                            val endX = ((loopRange.second.coerceAtLeast(0L).toFloat() / totalMs) * widthPx)
                                .coerceIn(startX, widthPx)
                            if (endX > startX) {
                                drawRect(
                                    color = loopBandColor,
                                    topLeft = Offset(startX, 0f),
                                    size = Size(endX - startX, heightPx),
                                )
                                drawLine(
                                    color = loopEdgeColor,
                                    start = Offset(startX, 0f),
                                    end = Offset(startX, heightPx),
                                    strokeWidth = playheadStrokePx,
                                )
                                drawLine(
                                    color = loopEdgeColor,
                                    start = Offset(endX, 0f),
                                    end = Offset(endX, heightPx),
                                    strokeWidth = playheadStrokePx,
                                )
                            }
                        }

                        if (hasUserPcm) {
                            val currentMs = holder.playheadMs.longValue.coerceAtLeast(0L).toFloat()
                            val playheadX = ((currentMs / totalMs) * widthPx).coerceIn(0f, widthPx)
                            drawLine(
                                color = playheadColor,
                                start = Offset(playheadX, 0f),
                                end = Offset(playheadX, heightPx),
                                strokeWidth = playheadStrokePx,
                            )
                        }
                    }
                },
        )

        if (!hasUserPcm) {
            Text(
                text = "音声データ退避済み",
                style = typography.sub,
                color = colors.voiceHitLine,
            )
        } else if (isBitmapMissing) {
            Text(
                text = "波形を生成中",
                style = typography.sub,
                color = colors.voiceHitLine,
            )
        }
    }
}
