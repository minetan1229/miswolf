package com.miswolf.app.ui

import com.miswolf.app.ui.components.StartupAnimationGate
import com.miswolf.app.ui.components.StartupMotionDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupPitchStaircaseTest {

    @Test
    fun startupAnimationGate_consumesExactlyOnce() {
        val gate = StartupAnimationGate()
        assertTrue(gate.tryConsume())
        assertFalse(gate.tryConsume())
        assertFalse(gate.tryConsume())
    }

    @Test
    fun sweepProgress_handlesBoundariesAndNonFiniteInputs() {
        assertEquals(0f, StartupMotionDefaults.computeSweepProgress(-0.5f), 1e-5f)
        assertEquals(0f, StartupMotionDefaults.computeSweepProgress(0f), 1e-5f)
        assertEquals(0f, StartupMotionDefaults.computeSweepProgress(Float.NaN), 1e-5f)
        assertEquals(
            1f,
            StartupMotionDefaults.computeSweepProgress(StartupMotionDefaults.SWEEP_END_FRACTION),
            1e-5f,
        )
        assertEquals(1f, StartupMotionDefaults.computeSweepProgress(1.5f), 1e-5f)
        assertEquals(1f, StartupMotionDefaults.computeSweepProgress(Float.POSITIVE_INFINITY), 1e-5f)
    }

    @Test
    fun barScaleY_providesVisibleRealTimeCvdDualEncodingLiftForAllBars() {
        for (barIndex in 0 until StartupMotionDefaults.BAR_COUNT) {
            var peak = 1f
            var liftedMs = 0
            for (ms in 0..StartupMotionDefaults.DURATION_MS) {
                val progress = ms.toFloat() / StartupMotionDefaults.DURATION_MS.toFloat()
                val scale = StartupMotionDefaults.computeBarScaleY(progress, barIndex)
                assertTrue("Scale must never shrink below 1.0", scale >= 1f)
                assertTrue(
                    "Scale must stay within 1.0 + CVD_SCALE_BOOST",
                    scale <= 1f + StartupMotionDefaults.CVD_SCALE_BOOST + 1e-4f,
                )
                if (scale > peak) peak = scale
                if (scale > 1.05f) liftedMs++
            }
            assertTrue("Bar $barIndex should lift visibly during pulse", peak > 1.13f)
            assertTrue(
                "Bar $barIndex must remain visibly lifted for >= 60ms (actual=${liftedMs}ms)",
                liftedMs >= 60,
            )
        }
        assertEquals(1f, StartupMotionDefaults.computeBarScaleY(Float.NaN, 1), 1e-5f)
        assertEquals(1f, StartupMotionDefaults.computeBarScaleY(0.5f, -1), 1e-5f)
        assertEquals(1f, StartupMotionDefaults.computeBarScaleY(0.5f, 99), 1e-5f)
    }

    @Test
    fun overlayAlpha_holdsOpaqueUntilFadeStart_andEndsTransparent() {
        assertEquals(1f, StartupMotionDefaults.computeOverlayAlpha(-0.2f), 1e-5f)
        assertEquals(1f, StartupMotionDefaults.computeOverlayAlpha(0f), 1e-5f)
        assertEquals(1f, StartupMotionDefaults.computeOverlayAlpha(Float.NaN), 1e-5f)
        assertEquals(
            1f,
            StartupMotionDefaults.computeOverlayAlpha(StartupMotionDefaults.FADE_START_FRACTION),
            1e-5f,
        )
        val midFade = StartupMotionDefaults.computeOverlayAlpha(0.87f)
        assertTrue("Alpha should smoothly decay during fade window", midFade in 0.01f..0.99f)
        assertEquals(0f, StartupMotionDefaults.computeOverlayAlpha(1f), 1e-5f)
        assertEquals(0f, StartupMotionDefaults.computeOverlayAlpha(1.5f), 1e-5f)
    }
}
