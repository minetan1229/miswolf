package com.miswolf.app.ui.canvas

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.theme.MiswolfTokens

private const val NORMAL_MIN_FRAME_DELTA_NS = 0L
private const val LIGHT_MIN_FRAME_DELTA_NS = 14_000_000L
private const val MODERATE_MIN_FRAME_DELTA_NS = 30_000_000L
private const val SEVERE_MIN_FRAME_DELTA_NS = 46_000_000L

private const val PITCH_GRID_DIVISIONS = 6
private const val MIDI_MIN = 48.0f
private const val MIDI_MAX = 84.0f
private const val MIDI_SPAN = MIDI_MAX - MIDI_MIN
private const val VISIBLE_WINDOW_MS = 6_000f

private const val GUIDE_BAR_MIDI_A = 60.0f
private const val GUIDE_BAR_MIDI_B = 64.0f
private const val GUIDE_BAR_MIDI_C = 67.0f

/**
 * Draw-phase-only karaoke pitch stage canvas following DD-6 §4.1 & §4.2:
 * - Frame polling runs inside `LaunchedEffect(isActive, thermalLevel)` wrapped with
 *   `repeatOnLifecycle(Lifecycle.State.STARTED)` using `withFrameNanos`.
 * - Frame polling is paced by [thermalLevel]:
 *   - NORMAL: uncapped refresh rate (0ms min delta)
 *   - LIGHT: ~60fps (14ms min delta)
 *   - MODERATE: ~30fps (30ms min delta)
 *   - SEVERE: ~20fps (46ms min delta)
 * - `drawTick` (`MutableLongState`) is mutated in the frame loop and read ONLY inside
 *   `onDrawBehind` so Compose recomposition count stays 0/s.
 * - Zero allocations inside `onDrawBehind` (all `Path`, `Stroke`, and `Color` instances
 *   are pre-allocated once in `drawWithCache`).
 */
@Composable
fun SingCanvas(
    frameState: SingCanvasFrameState,
    isActive: Boolean,
    thermalLevel: ThermalLevel,
    onPollFrame: () -> Unit,
    modifier: Modifier = Modifier,
    showNuanceMarkers: Boolean = false,
    isKaraokeMode: Boolean = true,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnPollFrame by rememberUpdatedState(onPollFrame)
    val drawTick = remember { mutableLongStateOf(0L) }

    val stageBg = MiswolfTokens.colors.stageBg
    val gridColor = MiswolfTokens.colors.guideBarFill
    val guideBarFill = MiswolfTokens.colors.guideBarFill
    val guideBarStroke = MiswolfTokens.colors.guideBarStroke
    val karaokeHit = MiswolfTokens.colors.karaokeHit
    val voiceHitLine = MiswolfTokens.colors.voiceHitLine
    val voiceMissLine = MiswolfTokens.colors.voiceMissLine
    val nuanceMarker = MiswolfTokens.colors.nuanceMarker

    val hairlineStrokeDp = MiswolfTokens.stroke.hairline
    val standardStrokeDp = MiswolfTokens.stroke.standard
    val voiceStrokeDp = MiswolfTokens.stroke.voiceLine
    val haloStrokeDp = MiswolfTokens.stroke.voiceHalo
    val guideBarMinWidthDp = MiswolfTokens.stroke.guideBarMinWidth
    val markerTriangleDp = MiswolfTokens.stroke.markerTriangle
    val guideCornerDp = MiswolfTokens.spacing.xs

    LaunchedEffect(isActive, thermalLevel, lifecycleOwner) {
        if (!isActive) return@LaunchedEffect
        val minDeltaNs = when (thermalLevel) {
            ThermalLevel.NORMAL -> NORMAL_MIN_FRAME_DELTA_NS
            ThermalLevel.LIGHT -> LIGHT_MIN_FRAME_DELTA_NS
            ThermalLevel.MODERATE -> MODERATE_MIN_FRAME_DELTA_NS
            ThermalLevel.SEVERE -> SEVERE_MIN_FRAME_DELTA_NS
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var lastPollNs = 0L
            var lastDrawnFrame = Long.MIN_VALUE
            var lastDrawnSeq = Long.MIN_VALUE
            var lastDrawnVer = Long.MIN_VALUE
            while (true) {
                withFrameNanos { frameTimeNs ->
                    if (lastPollNs == 0L || (frameTimeNs - lastPollNs) >= minDeltaNs) {
                        lastPollNs = frameTimeNs
                        currentOnPollFrame()
                        val dispFrame = frameState.latestDisplayFrame
                        val dspSeq = frameState.lastDspFrameSeq
                        val stateVer = frameState.stateVersion
                        if (lastDrawnFrame == Long.MIN_VALUE ||
                            dispFrame != lastDrawnFrame ||
                            dspSeq != lastDrawnSeq ||
                            stateVer != lastDrawnVer
                        ) {
                            lastDrawnFrame = dispFrame
                            lastDrawnSeq = dspSeq
                            lastDrawnVer = stateVer
                            drawTick.longValue = frameTimeNs
                        }
                    }
                }
            }
        }
    }

    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "音程ガイドと声の軌跡を表示する歌唱ステージ"
            }
            .drawWithCache {
                val widthPx = size.width
                val heightPx = size.height
                val hairlinePx = hairlineStrokeDp.toPx()
                val standardPx = standardStrokeDp.toPx()
                val voicePx = voiceStrokeDp.toPx()
                val haloPx = haloStrokeDp.toPx()
                val minBarWidthPx = guideBarMinWidthDp.toPx()
                val triSizePx = markerTriangleDp.toPx()
                val cornerPx = guideCornerDp.toPx()
                val cornerRadius = CornerRadius(cornerPx, cornerPx)

                // Pre-allocated Stroke & Path objects (ZERO allocations in onDrawBehind)
                val guideStrokeStyle = Stroke(width = standardPx)
                val hitHaloStyle = Stroke(
                    width = haloPx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val hitVoiceStyle = Stroke(
                    width = voicePx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val missVoiceStyle = Stroke(
                    width = voicePx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val nuanceStyle = Stroke(
                    width = standardPx,
                    cap = StrokeCap.Round,
                )

                val hitPath = Path()
                val missPath = Path()
                val triPath = Path()
                val breathPath = Path()
                val haloColor = Color(
                    red = karaokeHit.red,
                    green = karaokeHit.green,
                    blue = karaokeHit.blue,
                    alpha = 0.35f,
                )
                val playheadColor = Color(
                    red = voiceHitLine.red,
                    green = voiceHitLine.green,
                    blue = voiceHitLine.blue,
                    alpha = 0.65f,
                )

                // Helper math precomputed from canvas bounds
                val barHeightPx = (heightPx / (PITCH_GRID_DIVISIONS * 2.2f)).coerceAtLeast(minBarWidthPx)
                val playheadX = widthPx * 0.72f
                val pxPerMs = if (VISIBLE_WINDOW_MS > 0f) playheadX / VISIBLE_WINDOW_MS else 0f

                fun midiToY(midi: Float): Float {
                    val clamped = midi.coerceIn(MIDI_MIN, MIDI_MAX)
                    val norm = (clamped - MIDI_MIN) / MIDI_SPAN
                    return heightPx - (norm * heightPx * 0.84f + heightPx * 0.08f)
                }

                // Precomputed guide bar geometry (3 static phrase bars for visual scaffold)
                val guideStart0 = widthPx * 0.06f
                val guideW0 = maxOf(widthPx * 0.24f, minBarWidthPx)
                val guideY0 = midiToY(GUIDE_BAR_MIDI_A) - barHeightPx * 0.5f

                val guideStart1 = widthPx * 0.34f
                val guideW1 = maxOf(widthPx * 0.28f, minBarWidthPx)
                val guideY1 = midiToY(GUIDE_BAR_MIDI_B) - barHeightPx * 0.5f

                val guideStart2 = widthPx * 0.66f
                val guideW2 = maxOf(widthPx * 0.26f, minBarWidthPx)
                val guideY2 = midiToY(GUIDE_BAR_MIDI_C) - barHeightPx * 0.5f

                onDrawBehind {
                    // Read drawTick ONLY inside DrawScope so Compose skips recomposition (0/s).
                    @Suppress("UNUSED_VARIABLE")
                    val currentTick = drawTick.longValue
                    val latestMs = frameState.latestDisplayFrame / SingCanvasFrameState.FRAMES_PER_MS
                    val windowStartMs = latestMs - VISIBLE_WINDOW_MS.toLong()

                    // 1. Stage background
                    drawRect(color = stageBg)

                    // 2. Horizontal pitch grid hairlines
                    for (i in 1 until PITCH_GRID_DIVISIONS) {
                        val y = heightPx * i / PITCH_GRID_DIVISIONS.toFloat()
                        drawLine(
                            color = gridColor,
                            start = Offset(0f, y),
                            end = Offset(widthPx, y),
                            strokeWidth = hairlinePx,
                        )
                    }

                    // 3. Guide note bars (Karaoke mode only; Solo omits static guide bars per DESIGN.md §4)
                    if (isKaraokeMode) {
                        frameState.syncGuideWindow(latestMs)
                    }
                    val guideNoteCount = if (isKaraokeMode) frameState.guideNoteCount else 0
                    val usePageWindow = isKaraokeMode && guideNoteCount > 0
                    val pageStart = if (usePageWindow) frameState.currentPageStartMs else windowStartMs
                    val pageEnd = if (usePageWindow) {
                        frameState.currentPageEndMs
                    } else {
                        windowStartMs + VISIBLE_WINDOW_MS.toLong()
                    }
                    val pageSpan = maxOf(1L, pageEnd - pageStart)
                    val activeStartMs = if (usePageWindow) pageStart else windowStartMs
                    val activePxPerMs = if (usePageWindow) widthPx / pageSpan.toFloat() else pxPerMs
                    val activePlayheadX = if (usePageWindow) {
                        ((latestMs - pageStart).toFloat() / pageSpan.toFloat() * widthPx).coerceIn(0f, widthPx)
                    } else {
                        playheadX
                    }

                    if (isKaraokeMode) {
                        if (guideNoteCount > 0) {
                            val gStarts = frameState.guideStartMs
                            val gEnds = frameState.guideEndMs
                            val gMidis = frameState.guideMidi
                            for (i in 0 until guideNoteCount) {
                                val gsMs = gStarts[i]
                                if (gsMs > pageEnd) break
                                val geMs = gEnds[i]
                                if (geMs < pageStart) continue
                                val sx = ((gsMs - pageStart) * activePxPerMs).coerceIn(0f, widthPx)
                                val ex = ((geMs - pageStart) * activePxPerMs).coerceIn(sx, widthPx)
                                val barW = minOf(maxOf(ex - sx, minBarWidthPx), widthPx - sx)
                                if (barW <= 0f) continue
                                val barY = midiToY(gMidis[i]) - barHeightPx * 0.5f
                                val topLeft = Offset(sx, barY)
                                val barSize = Size(barW, barHeightPx)
                                drawRoundRect(guideBarFill, topLeft, barSize, cornerRadius)
                                drawRoundRect(guideBarStroke, topLeft, barSize, cornerRadius, style = guideStrokeStyle)
                            }
                        } else {
                            val topLeft0 = Offset(guideStart0, guideY0)
                            val size0 = Size(minOf(guideW0, widthPx - guideStart0), barHeightPx)
                            drawRoundRect(guideBarFill, topLeft0, size0, cornerRadius)
                            drawRoundRect(guideBarStroke, topLeft0, size0, cornerRadius, style = guideStrokeStyle)

                            val topLeft1 = Offset(guideStart1, guideY1)
                            val size1 = Size(minOf(guideW1, widthPx - guideStart1), barHeightPx)
                            drawRoundRect(guideBarFill, topLeft1, size1, cornerRadius)
                            drawRoundRect(guideBarStroke, topLeft1, size1, cornerRadius, style = guideStrokeStyle)

                            val topLeft2 = Offset(guideStart2, guideY2)
                            val size2 = Size(minOf(guideW2, widthPx - guideStart2), barHeightPx)
                            drawRoundRect(guideBarFill, topLeft2, size2, cornerRadius)
                            drawRoundRect(guideBarStroke, topLeft2, size2, cornerRadius, style = guideStrokeStyle)
                        }
                    }

                    // 4 & 5. Clip RLE + voice trace to playhead and early-break past latestMs
                    clipRect(left = 0f, top = 0f, right = activePlayheadX, bottom = heightPx) {
                        // 4. RLE hit/miss voice highlight bars with CVD dual-encoding (zero alloc)
                        val spanCount = frameState.rleSpanCount
                        val spans = frameState.rleSpans
                        val rleBarTop = heightPx * 0.88f
                        val rleBarH = (heightPx * 0.045f).coerceAtLeast(standardPx * 2f)
                        val missBarTop = rleBarTop + rleBarH * 0.5f
                        val missBarH = rleBarH * 0.5f
                        val dashW = (standardPx * 3f).coerceAtLeast(1f)
                        val dashStep = (standardPx * 5f).coerceAtLeast(2f)
                        for (i in 0 until spanCount) {
                            val base = i * 3
                            val sMs = spans[base]
                            if (sMs > latestMs) break
                            val eMs = spans[base + 1]
                            val matched = spans[base + 2] == 1
                            if (eMs < activeStartMs) continue
                            val sx = ((sMs - activeStartMs) * activePxPerMs).coerceIn(0f, activePlayheadX)
                            val ex = ((eMs - activeStartMs) * activePxPerMs).coerceIn(0f, activePlayheadX)
                            if (ex > sx) {
                                if (matched) {
                                    drawRect(
                                        color = karaokeHit,
                                        topLeft = Offset(sx, rleBarTop),
                                        size = Size(ex - sx, rleBarH),
                                    )
                                } else {
                                    var dashX = sx
                                    while (dashX < ex) {
                                        val segW = minOf(dashW, ex - dashX)
                                        drawRect(
                                            color = voiceMissLine,
                                            topLeft = Offset(dashX, missBarTop),
                                            size = Size(segW, missBarH),
                                        )
                                        dashX += dashStep
                                    }
                                }
                            }
                        }

                        // 5. Voice polyline built in pre-allocated hitPath & missPath using per-frame flags
                        hitPath.reset()
                        missPath.reset()
                        val count = frameState.frameCount
                        if (count > 0) {
                            val cap = SingCanvasFrameState.RING_CAPACITY
                            val startIdx = (frameState.headIndex - count + cap) % cap
                            var hasHitPrev = false
                            var hasMissPrev = false
                            var prevX = 0f
                            var prevY = 0f
                            var hasPrev = false
                            var lastMatched = false
                            var lastPitchHigh = false

                            for (k in 0 until count) {
                                val idx = (startIdx + k) % cap
                                val tMs = frameState.timesMs[idx]
                                if (tMs > latestMs) break
                                val frameFlags = frameState.flags[idx].toInt()
                                val isVoiced = (frameFlags and SingCanvasFrameState.FLAG_VOICED.toInt()) != 0
                                if (!isVoiced) {
                                    hasHitPrev = false
                                    hasMissPrev = false
                                    hasPrev = false
                                    continue
                                }
                                if (tMs < activeStartMs) continue
                                val isMatched = (frameFlags and SingCanvasFrameState.FLAG_MATCHED.toInt()) != 0
                                val isPitchHigh = (frameFlags and SingCanvasFrameState.FLAG_PITCH_HIGH.toInt()) != 0
                                val x = ((tMs - activeStartMs) * activePxPerMs).coerceIn(0f, activePlayheadX)
                                val y = midiToY(frameState.midiValues[idx])

                                if (isMatched) {
                                    if (!hasHitPrev) {
                                        hitPath.moveTo(x, y)
                                        hasHitPrev = true
                                    } else {
                                        hitPath.lineTo(x, y)
                                    }
                                    hasMissPrev = false
                                } else {
                                    // Pseudo-dashed miss trace (skip every alternate segment to avoid PathEffect alloc)
                                    if (!hasMissPrev) {
                                        missPath.moveTo(x, y)
                                        hasMissPrev = true
                                    } else if ((k and 1) == 0 && hasPrev) {
                                        missPath.moveTo(prevX, prevY)
                                        missPath.lineTo(x, y)
                                    }
                                    hasHitPrev = false
                                }
                                prevX = x
                                prevY = y
                                hasPrev = true
                                lastMatched = isMatched
                                lastPitchHigh = isPitchHigh
                            }

                            // Draw hit halo + white core line
                            drawPath(hitPath, color = haloColor, style = hitHaloStyle)
                            drawPath(hitPath, color = voiceHitLine, style = hitVoiceStyle)

                            // Draw CVD-safe miss coral trace
                            drawPath(missPath, color = voiceMissLine, style = missVoiceStyle)

                            // Draw latest head marker & CVD direction triangle when off-pitch
                            if (hasPrev) {
                                drawCircle(
                                    color = if (lastMatched) karaokeHit else voiceMissLine,
                                    radius = voicePx * 1.8f,
                                    center = Offset(prevX, prevY),
                                )
                                if (showNuanceMarkers && lastMatched) {
                                    drawCircle(
                                        color = nuanceMarker,
                                        radius = standardPx * 1.4f,
                                        center = Offset(prevX, prevY - voicePx * 2.4f),
                                    )
                                }
                                if (!lastMatched) {
                                    triPath.reset()
                                    val ty = if (lastPitchHigh) {
                                        (prevY + barHeightPx * 0.6f).coerceIn(triSizePx, heightPx - triSizePx)
                                    } else {
                                        (prevY - barHeightPx * 0.6f).coerceIn(triSizePx, heightPx - triSizePx)
                                    }
                                    if (lastPitchHigh) {
                                        // Pitch high -> point DOWN
                                        triPath.moveTo(prevX, ty + triSizePx)
                                        triPath.lineTo(prevX - triSizePx * 0.6f, ty)
                                        triPath.lineTo(prevX + triSizePx * 0.6f, ty)
                                    } else {
                                        // Pitch low -> point UP
                                        triPath.moveTo(prevX, ty - triSizePx)
                                        triPath.lineTo(prevX - triSizePx * 0.6f, ty)
                                        triPath.lineTo(prevX + triSizePx * 0.6f, ty)
                                    }
                                    triPath.close()
                                    drawPath(triPath, color = voiceMissLine)
                                }
                            }
                        }
                    }

                    // 6. Breath cue indicator near playhead (Karaoke mode only)
                    if (isKaraokeMode) {
                        val guideTrack = frameState.activeGuideTrack
                        val hasRealCue = guideTrack != null &&
                            guideTrack.findNextBreathCue(latestMs, frameState.breathCueScratch)
                        val cueProgress = if (hasRealCue) {
                            SingCanvasFrameState.computeBreathCueProgress(
                                nextPhraseStartMs = frameState.breathCueScratch[0],
                                currentMs = latestMs,
                                gapMs = frameState.breathCueScratch[1],
                            )
                        } else {
                            -1.0f
                        }
                        if (cueProgress >= 0f) {
                            val cueMaxW = widthPx * 0.16f
                            val cueY = heightPx * 0.1f
                            breathPath.reset()
                            breathPath.moveTo(activePlayheadX - cueMaxW * (1f - cueProgress), cueY)
                            breathPath.lineTo(activePlayheadX, cueY)
                            drawPath(breathPath, color = nuanceMarker, style = nuanceStyle)
                        }
                    }

                    // 7. Playhead cursor line
                    drawLine(
                        color = playheadColor,
                        start = Offset(activePlayheadX, 0f),
                        end = Offset(activePlayheadX, heightPx),
                        strokeWidth = standardPx,
                    )
                }
            },
    )
}
