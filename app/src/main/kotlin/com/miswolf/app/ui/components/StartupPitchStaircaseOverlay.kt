package com.miswolf.app.ui.components

import android.accessibilityservice.AccessibilityServiceInfo
import android.animation.ValueAnimator
import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.miswolf.app.R
import com.miswolf.app.ui.theme.MiswolfTokens
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pure process-wide one-shot gate ensuring the startup animation runs at most once per cold start.
 */
class StartupAnimationGate {
    private val consumed = AtomicBoolean(false)

    fun tryConsume(): Boolean = consumed.compareAndSet(false, true)
}

/**
 * Pure deterministic timing and CVD dual-encoding math for the Pitch Staircase Step startup animation.
 */
object StartupMotionDefaults {
    const val DURATION_MS: Int = 550
    const val SWEEP_END_FRACTION: Float = 0.68f
    const val FADE_START_FRACTION: Float = 0.74f
    const val BAR_COUNT: Int = 3
    const val CVD_SCALE_BOOST: Float = 0.14f

    private const val NANOS_PER_MILLISECOND: Long = 1_000_000L

    // Real-time progress windows (0.20 * 550ms = 110ms per bar) so CVD height lift stays clearly visible at 60-120fps.
    private const val BAR_PULSE_DURATION_FRACTION: Float = 0.20f
    private val BAR_PULSE_START_FRACTIONS = floatArrayOf(0.14f, 0.32f, 0.50f)

    internal const val DURATION_NANOS: Long = DURATION_MS * NANOS_PER_MILLISECOND

    private fun Float.clamp01(): Float = if (isNaN()) 0f else coerceIn(0f, 1f)

    fun easeOutCubic(t: Float): Float {
        val c = t.clamp01()
        val inv = 1f - c
        return 1f - inv * inv * inv
    }

    fun easeInOutCubic(t: Float): Float {
        val c = t.clamp01()
        return if (c < 0.5f) {
            4f * c * c * c
        } else {
            val f = -2f * c + 2f
            1f - (f * f * f) / 2f
        }
    }

    fun computeSweepProgress(progress: Float): Float {
        val raw = (progress.clamp01() / SWEEP_END_FRACTION).clamp01()
        return easeInOutCubic(raw)
    }

    fun computeBarScaleY(progress: Float, barIndex: Int): Float {
        if (barIndex !in 0 until BAR_COUNT) return 1f
        val start = BAR_PULSE_START_FRACTIONS[barIndex]
        val local = ((progress.clamp01() - start) / BAR_PULSE_DURATION_FRACTION).clamp01()
        return 1f + CVD_SCALE_BOOST * sin(local * PI).toFloat()
    }

    fun computeOverlayAlpha(progress: Float): Float {
        val clamped = progress.clamp01()
        if (clamped < FADE_START_FRACTION) return 1f
        val fadeFraction = ((clamped - FADE_START_FRACTION) / (1f - FADE_START_FRACTION)).clamp01()
        return (1f - easeOutCubic(fadeFraction)).clamp01()
    }
}

/**
 * Skips the startup overlay (0ms) when reduced motion is active or spoken/touch-exploration
 * accessibility services are enabled.
 */
fun shouldSkipStartupAnimation(context: Context): Boolean {
    val animatorsEnabled = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
    if (!animatorsEnabled) return true

    val accessibilityManager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        ?: return false
    if (!accessibilityManager.isEnabled) return false
    if (accessibilityManager.isTouchExplorationEnabled) return true

    return runCatching {
        accessibilityManager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
            .isNotEmpty()
    }.getOrDefault(false)
}

/**
 * Cold-start Pitch Staircase Step overlay (DESIGN.md v1.1.2).
 *
 * Driven via [withFrameNanos] and read strictly in draw / graphicsLayer phases so layout
 * recomposition stays 0 across 60-120fps devices. Tapping anywhere or pressing Back skips immediately.
 */
@Composable
fun StartupPitchStaircaseOverlay(
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var progress by remember { mutableFloatStateOf(0f) }
    val finished = remember { AtomicBoolean(false) }
    val latestOnFinished by rememberUpdatedState(onFinished)
    val lifecycleOwner = LocalLifecycleOwner.current

    val finishOnce = remember {
        {
            if (finished.compareAndSet(false, true)) {
                latestOnFinished()
            }
        }
    }

    BackHandler(enabled = !finished.get()) {
        finishOnce()
    }

    LaunchedEffect(lifecycleOwner) {
        var accumulatedNanos = 0L
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var lastFrameNanos = -1L
            while (!finished.get()) {
                val nowNanos = withFrameNanos { it }
                if (finished.get()) break
                if (lastFrameNanos >= 0L) {
                    accumulatedNanos += (nowNanos - lastFrameNanos).coerceAtLeast(0L)
                }
                lastFrameNanos = nowNanos
                val fraction = (accumulatedNanos.toFloat() / StartupMotionDefaults.DURATION_NANOS.toFloat())
                    .coerceIn(0f, 1f)
                progress = fraction
                if (fraction >= 1f) {
                    finishOnce()
                    break
                }
            }
        }
    }

    StartupPitchStaircaseContent(
        progressProvider = { progress },
        onSkip = finishOnce,
        modifier = modifier,
    )
}

/**
 * Stateless, deterministic Pitch Staircase Step surface for both live playback and Roborazzi snapshots.
 */
@Composable
fun StartupPitchStaircaseContent(
    progressProvider: () -> Float,
    onSkip: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val startup = MiswolfTokens.startup
    val appName = stringResource(R.string.app_name)
    val skipActionLabel = stringResource(R.string.startup_skip_action)
    val latestOnSkip by rememberUpdatedState(onSkip)

    val tapModifier = if (onSkip != null) {
        Modifier.pointerInput(true) {
            detectTapGestures(onTap = { latestOnSkip?.invoke() })
        }
    } else {
        Modifier
    }

    val semanticsModifier = if (onSkip != null) {
        Modifier.clearAndSetSemantics {
            contentDescription = appName
            onClick(label = skipActionLabel) {
                latestOnSkip?.invoke()
                true
            }
        }
    } else {
        Modifier.clearAndSetSemantics {
            contentDescription = appName
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawBehind {
                // Draw canvas background directly with per-frame alpha to avoid full-screen saveLayer overhead.
                drawRect(
                    color = colors.canvas,
                    alpha = StartupMotionDefaults.computeOverlayAlpha(progressProvider()),
                )
            }
            .then(tapModifier)
            .then(semanticsModifier),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.graphicsLayer {
                alpha = StartupMotionDefaults.computeOverlayAlpha(progressProvider())
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(
                        width = startup.stageWidth,
                        height = startup.stageHeight,
                    )
                    .drawWithCache {
                        val barW = startup.barWidth.toPx()
                        val barH = startup.barHeight.toPx()
                        val padX = startup.barHorizontalPadding.toPx()
                        val gapX = startup.barStepGapX.toPx()
                        val riseY = startup.barStepRiseY.toPx()
                        val topOffset = startup.barTopOffset.toPx()
                        val playheadW = startup.playheadWidth.toPx()
                        val playheadInset = startup.playheadInsetY.toPx()
                        val corner = CornerRadius(barH / 2f, barH / 2f)
                        val borderStroke = Stroke(width = startup.barBorderWidth.toPx())
                        val barSize = Size(barW, barH)
                        val barLefts = FloatArray(StartupMotionDefaults.BAR_COUNT) { idx ->
                            padX + idx * (barW + gapX)
                        }
                        val barTops = FloatArray(StartupMotionDefaults.BAR_COUNT) { idx ->
                            topOffset + (StartupMotionDefaults.BAR_COUNT - 1 - idx) * riseY
                        }
                        val scaleYs = FloatArray(StartupMotionDefaults.BAR_COUNT)

                        onDrawBehind {
                            val currentProgress = progressProvider()
                            val sweepProgress = StartupMotionDefaults.computeSweepProgress(currentProgress)
                            for (i in 0 until StartupMotionDefaults.BAR_COUNT) {
                                scaleYs[i] = StartupMotionDefaults.computeBarScaleY(currentProgress, i)
                            }

                            if (sweepProgress >= 1f) {
                                drawStaircaseBars(
                                    fillColor = colors.karaokeHit,
                                    borderColor = colors.ink,
                                    borderStroke = borderStroke,
                                    barLefts = barLefts,
                                    barTops = barTops,
                                    scaleYs = scaleYs,
                                    barSize = barSize,
                                    corner = corner,
                                )
                            } else {
                                drawStaircaseBars(
                                    fillColor = colors.guideBarFill,
                                    borderColor = colors.ink,
                                    borderStroke = borderStroke,
                                    barLefts = barLefts,
                                    barTops = barTops,
                                    scaleYs = scaleYs,
                                    barSize = barSize,
                                    corner = corner,
                                )

                                val playheadX = (sweepProgress * (size.width - playheadW))
                                    .coerceIn(0f, size.width)
                                clipRect(
                                    left = 0f,
                                    top = 0f,
                                    right = playheadX,
                                    bottom = size.height,
                                ) {
                                    drawStaircaseBars(
                                        fillColor = colors.karaokeHit,
                                        borderColor = colors.ink,
                                        borderStroke = borderStroke,
                                        barLefts = barLefts,
                                        barTops = barTops,
                                        scaleYs = scaleYs,
                                        barSize = barSize,
                                        corner = corner,
                                    )
                                }

                                drawRect(
                                    color = colors.ink,
                                    topLeft = Offset(playheadX, playheadInset),
                                    size = Size(
                                        playheadW,
                                        (size.height - playheadInset * 2f).coerceAtLeast(0f),
                                    ),
                                )
                            }
                        }
                    },
            )

            Spacer(modifier = Modifier.height(startup.wordmarkGap))

            Text(
                text = appName,
                style = typography.lyric,
                color = colors.ink,
                maxLines = 1,
            )
        }
    }
}

private fun DrawScope.drawStaircaseBars(
    fillColor: Color,
    borderColor: Color,
    borderStroke: Stroke,
    barLefts: FloatArray,
    barTops: FloatArray,
    scaleYs: FloatArray,
    barSize: Size,
    corner: CornerRadius,
) {
    for (index in 0 until StartupMotionDefaults.BAR_COUNT) {
        val left = barLefts[index]
        val top = barTops[index]
        val pivot = Offset(left + barSize.width / 2f, top + barSize.height / 2f)
        scale(scaleX = 1f, scaleY = scaleYs[index], pivot = pivot) {
            val topLeft = Offset(left, top)
            drawRoundRect(
                color = fillColor,
                topLeft = topLeft,
                size = barSize,
                cornerRadius = corner,
            )
            drawRoundRect(
                color = borderColor,
                topLeft = topLeft,
                size = barSize,
                cornerRadius = corner,
                style = borderStroke,
            )
        }
    }
}
