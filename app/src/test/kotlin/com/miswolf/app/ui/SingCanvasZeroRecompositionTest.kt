package com.miswolf.app.ui

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import com.miswolf.app.ui.canvas.SingCanvas
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.theme.MiswolfTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * CI Compose / Robolectric test verifying DD-6 §4.1 zero-recomposition guarantee:
 * updating [SingCanvasFrameState] inside [SingCanvas] across frames triggers 0 recompositions
 * of the SingCanvas host scope.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SingCanvasZeroRecompositionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun updatingFrameStateAcrossFramesTriggersZeroRecompositions() {
        val frameState = SingCanvasFrameState()
        var frameSeq = 0L
        var recompositionCount = 0

        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            val stableState = remember { frameState }
            MiswolfTheme {
                SideEffect {
                    recompositionCount++
                }
                SingCanvas(
                    frameState = stableState,
                    isActive = true,
                    thermalLevel = ThermalLevel.NORMAL,
                    onPollFrame = {
                        frameSeq++
                        stableState.ingestRealtimeFrame(
                            mediaFramePos = 2_000L + frameSeq * 480L,
                            dspFrameSeq = frameSeq,
                            smoothedF0Midi = 60.0f + (frameSeq % 5) * 0.05f,
                            voiced = true,
                            latencyOffsetSamples = 0L,
                            guideMidi = 60.0f,
                        )
                    },
                )
            }
        }

        repeat(2) {
            composeTestRule.mainClock.advanceTimeByFrame()
        }
        val baselineRecompositions = recompositionCount

        repeat(120) {
            composeTestRule.mainClock.advanceTimeByFrame()
        }
        assertTrue("onPollFrame must be invoked across frames", frameSeq > 0L)
        assertEquals(
            "SingCanvas composition must not recompose during 120fps draw-phase updates",
            baselineRecompositions,
            recompositionCount,
        )
    }
}
