package com.miswolf.app.ui.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-Kotlin JVM unit tests for [SingCanvasFrameState] per DD-6 §4 and §7.
 * Zero `android.*` / `androidx.*` dependencies.
 */
class SingCanvasFrameStateTest {

    @Test
    fun computeDisplayFrameAppliesFormulaAndClamps() {
        // Normal case: 10000 - 1000 - 1504 = 7496
        assertEquals(7496L, SingCanvasFrameState.computeDisplayFrame(10_000L, 1_000L))

        // Zero latency: 5000 - 0 - 1504 = 3496
        assertEquals(3496L, SingCanvasFrameState.computeDisplayFrame(5_000L, 0L))

        // Negative latency clamped to 0: 5000 - max(0, -500) - 1504 = 3496
        assertEquals(3496L, SingCanvasFrameState.computeDisplayFrame(5_000L, -500L))

        // Underflow clamped to 0
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(1_000L, 0L))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(1_504L, 0L))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(2_000L, 1_000L))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(0L, 500L))
    }

    @Test
    fun ingestRealtimeFrameSkipsDuplicateDspFrameSeq() {
        val state = SingCanvasFrameState()

        val first = state.ingestRealtimeFrame(
            mediaFramePos = 4_800L,
            dspFrameSeq = 1L,
            smoothedF0Midi = 60.0f,
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertTrue(first)
        assertEquals(1, state.frameCount)
        assertEquals(1, state.headIndex)

        // Duplicate sequence must be ignored
        val dup = state.ingestRealtimeFrame(
            mediaFramePos = 5_280L,
            dspFrameSeq = 1L,
            smoothedF0Midi = 62.0f,
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertFalse(dup)
        assertEquals(1, state.frameCount)
        assertEquals(1, state.headIndex)

        // Next sequence is accepted
        val second = state.ingestRealtimeFrame(
            mediaFramePos = 5_280L,
            dspFrameSeq = 2L,
            smoothedF0Midi = 60.0f,
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertTrue(second)
        assertEquals(2, state.frameCount)
        assertEquals(2, state.headIndex)
    }

    @Test
    fun ringBufferWrapsAroundPast1024Frames() {
        val state = SingCanvasFrameState()
        val totalFrames = SingCanvasFrameState.RING_CAPACITY + 100

        for (i in 0 until totalFrames) {
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L, // 10ms per frame at 48kHz
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 60.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
            )
        }

        assertEquals(SingCanvasFrameState.RING_CAPACITY, state.frameCount)
        assertEquals(100, state.headIndex)
    }

    @Test
    fun movingMedian250msRequiresAtLeast3VoicedFramesAndIgnoresOutliers() {
        val state = SingCanvasFrameState()

        // 1st voiced frame -> NaN
        state.ingestRealtimeFrame(
            mediaFramePos = 2_000L,
            dspFrameSeq = 1L,
            smoothedF0Midi = 60.0f,
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertTrue(state.latestMedianMidi.isNaN())

        // 2nd voiced frame -> NaN
        state.ingestRealtimeFrame(
            mediaFramePos = 2_480L,
            dspFrameSeq = 2L,
            smoothedF0Midi = 72.0f, // outlier
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertTrue(state.latestMedianMidi.isNaN())

        // 3rd voiced frame -> median of [60.0, 60.1, 72.0] = 60.1
        state.ingestRealtimeFrame(
            mediaFramePos = 2_960L,
            dspFrameSeq = 3L,
            smoothedF0Midi = 60.1f,
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertEquals(60.1f, state.latestMedianMidi, 1e-4f)
        assertTrue(state.latestMatched)
    }

    @Test
    fun hitMissEvaluationRespects35CentThresholdTuningOffsetAndOctaveShift() {
        val state = SingCanvasFrameState()

        // Feed 3 identical voiced frames at MIDI 60.34 against guide 60.0 (34 cents <= 35.0)
        for (i in 1..3) {
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L,
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 60.34f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
                tuningOffsetCent = 12.5f,
                octaveShift = 0,
            )
        }
        assertTrue("34 cents should match (<= 35.0)", state.latestMatched)

        // Feed 3 frames at MIDI 60.36 against guide 60.0 (36 cents > 35.0)
        state.reset()
        for (i in 1..3) {
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L,
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 60.36f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
                tuningOffsetCent = 12.5f,
                octaveShift = 0,
            )
        }
        assertFalse("36 cents should miss (> 35.0)", state.latestMatched)

        // Feed 3 frames one octave lower (MIDI 48.0) with octaveShift = +1 -> aligned 60.0 matches guide 60.0
        state.reset()
        for (i in 1..3) {
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L,
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 48.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
                tuningOffsetCent = 0.0f,
                octaveShift = 1,
            )
        }
        assertTrue("octaveShift=+1 should align 48.0 to 60.0", state.latestMatched)
    }

    @Test
    fun rleSpanMergesAdjacentSameFlagAndClampsAtMaxRleSpans() {
        val state = SingCanvasFrameState()

        // Same matchedFlag (unmatched because < 3 voiced frames -> then matched -> then merged)
        for (i in 1..5) {
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L,
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 60.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
            )
        }
        // Frames 1..2: unmatched (span 0), Frames 3..5: matched (span 1)
        assertEquals(2, state.rleSpanCount)
        assertEquals(0, state.rleSpans[2]) // unmatched
        assertEquals(1, state.rleSpans[5]) // matched

        // Force > MAX_RLE_SPANS alternating transitions
        state.reset()
        // Prime median window with 3 voiced frames far from guide
        val totalTransitions = SingCanvasFrameState.MAX_RLE_SPANS + 50
        for (i in 0 until totalTransitions) {
            val guideMidi = if (i % 2 == 0) 60.0f else 72.0f
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L,
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 60.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = guideMidi,
            )
        }
        assertEquals(SingCanvasFrameState.MAX_RLE_SPANS, state.rleSpanCount)
    }

    @Test
    fun computeBreathCueProgressRespectsGapAndRemainingBoundaries() {
        // gapMs < 500 -> always negative (< 0f)
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(1000L, 500L, 499L) < 0.0f)
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(1000L, 900L, 0L) < 0.0f)

        // remMs outside 0..1200 -> negative (< 0f)
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(2000L, 799L, 1200L) < 0.0f)
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(2000L, 2001L, 1200L) < 0.0f)

        // gapMs = 800, cueDur = 800
        assertTrue(SingCanvasFrameState.computeBreathCueProgress(2000L, 1100L, 800L) < 0.0f) // remMs = 900 > 800
        val start = SingCanvasFrameState.computeBreathCueProgress(2000L, 1200L, 800L)
        val mid = SingCanvasFrameState.computeBreathCueProgress(2000L, 1600L, 800L)
        val end = SingCanvasFrameState.computeBreathCueProgress(2000L, 2000L, 800L)
        assertEquals(0.0f, start, 1e-4f)
        assertEquals(0.5f, mid, 1e-4f)
        assertEquals(1.0f, end, 1e-4f)

        // Monotonic check across 0..1200 for gapMs = 2000 (clamped to cueDur = 1200)
        var prev = -1.0f
        for (currentMs in 800L..2000L step 100L) {
            val p = SingCanvasFrameState.computeBreathCueProgress(2000L, currentMs, 2000L)
            assertTrue(p in 0.0f..1.0f)
            assertTrue("Progress must be monotonic: prev=$prev, current=$p", p >= prev)
            prev = p
        }
    }

    @Test
    fun ingestRealtimeFrameAcceptsLongMinValueFirstAndRejectsOutOfOrder() {
        val state = SingCanvasFrameState()

        val first = state.ingestRealtimeFrame(
            mediaFramePos = 4_800L,
            dspFrameSeq = Long.MIN_VALUE,
            smoothedF0Midi = 60.0f,
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertTrue("First frame with Long.MIN_VALUE seq must be accepted", first)
        assertEquals(1, state.frameCount)

        // Duplicate Long.MIN_VALUE must be rejected
        assertFalse(
            state.ingestRealtimeFrame(
                mediaFramePos = 5_280L,
                dspFrameSeq = Long.MIN_VALUE,
                smoothedF0Midi = 60.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
            ),
        )

        // Forward seq accepted, then out-of-order lower seq rejected
        assertTrue(
            state.ingestRealtimeFrame(
                mediaFramePos = 5_280L,
                dspFrameSeq = 10L,
                smoothedF0Midi = 60.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
            ),
        )
        assertFalse(
            state.ingestRealtimeFrame(
                mediaFramePos = 5_760L,
                dspFrameSeq = 9L,
                smoothedF0Midi = 60.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
            ),
        )
        assertEquals(2, state.frameCount)
    }

    @Test
    fun perFrameMatchedAndPitchHighFlagsAreStored() {
        val state = SingCanvasFrameState()
        // 3 voiced frames slightly sharp (+50 cents vs guide 60.0 -> unmatched & high)
        for (i in 1..3) {
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L,
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 60.5f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
            )
        }
        val sharpFlag = state.flags[2].toInt()
        assertTrue((sharpFlag and SingCanvasFrameState.FLAG_VOICED.toInt()) != 0)
        assertFalse((sharpFlag and SingCanvasFrameState.FLAG_MATCHED.toInt()) != 0)
        assertTrue((sharpFlag and SingCanvasFrameState.FLAG_PITCH_HIGH.toInt()) != 0)

        // 3 voiced frames matching guide 60.0 (within 35 cents) and not high
        state.reset()
        for (i in 1..3) {
            state.ingestRealtimeFrame(
                mediaFramePos = 2_000L + i * 480L,
                dspFrameSeq = i.toLong(),
                smoothedF0Midi = 60.0f,
                voiced = true,
                latencyOffsetSamples = 0L,
                guideMidi = 60.0f,
            )
        }
        val matchFlag = state.flags[2].toInt()
        assertTrue((matchFlag and SingCanvasFrameState.FLAG_VOICED.toInt()) != 0)
        assertTrue((matchFlag and SingCanvasFrameState.FLAG_MATCHED.toInt()) != 0)
        assertFalse((matchFlag and SingCanvasFrameState.FLAG_PITCH_HIGH.toInt()) != 0)
    }

    @Test
    fun rleSpanSaturatesAtIntMaxValue() {
        val state = SingCanvasFrameState()
        val hugeMediaPos = Int.MAX_VALUE.toLong() * SingCanvasFrameState.FRAMES_PER_MS + 2_000L
        state.ingestRealtimeFrame(
            mediaFramePos = hugeMediaPos,
            dspFrameSeq = 1L,
            smoothedF0Midi = 60.0f,
            voiced = true,
            latencyOffsetSamples = 0L,
            guideMidi = 60.0f,
        )
        assertEquals(1, state.rleSpanCount)
        assertEquals(Int.MAX_VALUE, state.rleSpans[1])
    }

    @Test
    fun computeWaveformPeaksNormalizesBucketsAndHandlesNonFinite() {
        // Empty input -> zeroed array of requested width
        val emptyPeaks = SingCanvasFrameState.computeWaveformPeaks(FloatArray(0), width = 4)
        assertEquals(4, emptyPeaks.size)
        assertTrue(emptyPeaks.all { it == 0.0f })

        // Width <= 0 -> empty array
        assertEquals(0, SingCanvasFrameState.computeWaveformPeaks(floatArrayOf(-20f), width = 0).size)

        // Bucket max in [-60, 0] -> [0, 1], NaN/Inf -> 0
        val input = floatArrayOf(
            -60.0f, -80.0f,         // bucket 0 -> 0.0
            -30.0f, Float.NaN,      // bucket 1 -> 0.5
            Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, // bucket 2 -> 0.0
            -10.0f, 5.0f,           // bucket 3 -> 1.0 (5.0 clamped to 0.0)
        )
        val peaks = SingCanvasFrameState.computeWaveformPeaks(input, width = 4)
        assertEquals(0.0f, peaks[0], 1e-4f)
        assertEquals(0.5f, peaks[1], 1e-4f)
        assertEquals(0.0f, peaks[2], 1e-4f)
        assertEquals(1.0f, peaks[3], 1e-4f)
    }
}
