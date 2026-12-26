package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

class CrossTrackAlignmentTest {
    private val scratch = PhraseStatsScratch()

    private fun alignSimple(
        user: com.miswolf.domain.contracts.ExtractedFeaturesDto,
        ref: com.miswolf.domain.contracts.ExtractedFeaturesDto,
        takeStartMediaFrame: Long = 0L,
    ): CrossTrackAlignmentResult {
        val refInput = DiagnosisReferenceInput.Present(
            songId = "song_align",
            features = ref,
            takeStartMediaFrame = takeStartMediaFrame,
        )
        val bounds = CrossTrackAlignment.computeAlignedBounds(user, refInput)
        return CrossTrackAlignment.align(
            user = user,
            ref = refInput,
            alignedPhrases = bounds.phrases,
            takeStartFrame = bounds.takeStartFrame,
            alignedLen = bounds.alignedLen,
            scratch = scratch,
        )
    }

    private fun gaussianFlux(frame: Int, centers: IntArray, shift: Double = 0.0, sigma: Double = 2.0): Float {
        var sum = 0.0
        for (c in centers) {
            val d = frame - (c + shift)
            sum += exp(-(d * d) / (2.0 * sigma * sigma))
        }
        return sum.toFloat()
    }

    @Test
    fun octaveShift_plus12AndMinus12Accepted() {
        val n = 200
        val ref = TestFeatureFixtures.buildFeatures(frameCount = n, sourceType = 1, defaultF0 = 60.0f)
        val userPlus12 = TestFeatureFixtures.buildFeatures(frameCount = n, defaultF0 = 72.0f)
        val userMinus12 = TestFeatureFixtures.buildFeatures(frameCount = n, defaultF0 = 48.0f)

        assertEquals(-1, alignSimple(userPlus12, ref).octaveShift)
        assertEquals(1, alignSimple(userMinus12, ref).octaveShift)
    }

    @Test
    fun octaveShift_rejectedWhenOriginCenteredMseDoesNotImproveBy15Pct() {
        val n = 100
        val ref = TestFeatureFixtures.buildFeatures(frameCount = n, sourceType = 1, defaultF0 = 60.0f)
        // Median is +12 (34 frames at +12), but 33 frames at -35 and 33 frames at +59 make
        // MSE(-1) / MSE(0) = 1457.94 / 1601.94 ~= 0.910 >= 0.85 => rejected back to 0.
        val user = TestFeatureFixtures.buildFeatures(frameCount = n) { f, soa, _, count ->
            val f0 = when {
                f < 34 -> 72.0f
                f < 67 -> 25.0f
                else -> 119.0f
            }
            TestFeatureFixtures.setCh(soa, count, MwChannel.F0_MIDI, f, f0)
        }

        assertEquals(0, alignSimple(user, ref).octaveShift)
    }

    @Test
    fun octaveShift_twoSidedTuningOffsetCancelsWithZeroBias() {
        val n = 200
        for (tuningCent in floatArrayOf(-50.0f, 50.0f)) {
            val offsetSt = tuningCent / 100.0f
            val ref = TestFeatureFixtures.buildFeatures(
                frameCount = n,
                sourceType = 1,
                tuningOffsetCent = tuningCent,
                defaultF0 = 60.0f + offsetSt,
            )
            val userAligned = TestFeatureFixtures.buildFeatures(
                frameCount = n,
                defaultF0 = 60.0f + offsetSt,
            )
            val userUpOct = TestFeatureFixtures.buildFeatures(
                frameCount = n,
                defaultF0 = 72.0f + offsetSt,
            )
            assertEquals(0, alignSimple(userAligned, ref).octaveShift)
            assertEquals(-1, alignSimple(userUpOct, ref).octaveShift)
        }
    }

    @Test
    fun octaveShift_fewerThan50SimultaneousVoicedFramesReturnsZero() {
        val n = 100
        val ref = TestFeatureFixtures.buildFeatures(frameCount = n, sourceType = 1, defaultF0 = 60.0f)
        val user = TestFeatureFixtures.buildFeatures(frameCount = n, defaultF0 = 72.0f) { f, _, flags, _ ->
            if (f >= 49) {
                flags[f] = 0
            }
        }
        assertEquals(0, alignSimple(user, ref).octaveShift)
    }

    @Test
    fun octaveShift_abLoopTakeStartMediaFrameAlignment() {
        val refLen = 300
        val takeStartFrame = 100
        val takeStartMediaFrame = takeStartFrame * 480L
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = refLen,
            sourceType = 1,
            phrases = listOf(PhraseBoundary(100, 220)),
        ) { f, soa, _, count ->
            // Before frame 100 ref is 48, from frame 100 onward ref is 60
            TestFeatureFixtures.setCh(soa, count, MwChannel.F0_MIDI, f, if (f < 100) 48.0f else 60.0f)
        }
        // User matches ref[100..220) shifted +12 st (72.0)
        val user = TestFeatureFixtures.buildFeatures(frameCount = 120, defaultF0 = 72.0f)

        val refInput = DiagnosisReferenceInput.Present(
            songId = "song_loop",
            features = ref,
            takeStartMediaFrame = takeStartMediaFrame,
        )
        val bounds = CrossTrackAlignment.computeAlignedBounds(user, refInput)
        assertEquals(takeStartFrame, bounds.takeStartFrame)
        assertEquals(120, bounds.alignedLen)
        assertEquals(listOf(PhraseBoundary(0, 120)), bounds.phrases)

        val result = CrossTrackAlignment.align(
            user = user,
            ref = refInput,
            alignedPhrases = bounds.phrases,
            takeStartFrame = bounds.takeStartFrame,
            alignedLen = bounds.alignedLen,
            scratch = scratch,
        )
        assertEquals(-1, result.octaveShift)
    }

    @Test
    fun rhythmCrossCorr_positiveLagIsUserLateAndNegativeLagIsUserEarly() {
        val n = 200
        val centers = intArrayOf(40, 90, 140)
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = n,
            sourceType = 1,
            phrases = listOf(PhraseBoundary(0, 100), PhraseBoundary(100, 200)),
        ) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers))
        }

        val userLate = TestFeatureFixtures.buildFeatures(frameCount = n) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers, shift = 5.0))
        }
        val lateRes = alignSimple(userLate, ref)
        assertFalse(lateRes.rhythmLagSaturated)
        assertEquals(50.0, lateRes.globalRhythmLagMs, 1.0)
        assertEquals(50.0, lateRes.rhythmErrorMeanMs, 1.0)
        assertEquals(2, lateRes.validRhythmPhrases)

        val userEarly = TestFeatureFixtures.buildFeatures(frameCount = n) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers, shift = -4.0))
        }
        val earlyRes = alignSimple(userEarly, ref)
        assertFalse(earlyRes.rhythmLagSaturated)
        assertEquals(-40.0, earlyRes.globalRhythmLagMs, 1.0)
        assertEquals(-40.0, earlyRes.rhythmErrorMeanMs, 1.0)
        assertEquals(2, earlyRes.validRhythmPhrases)
    }

    @Test
    fun rhythmCrossCorr_zeroDenominatorIsSafeAndMarksSaturated() {
        val n = 200
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = n,
            sourceType = 1,
            phrases = listOf(PhraseBoundary(0, 100), PhraseBoundary(100, 200)),
            defaultFlux = 0.0f,
        )
        val user = TestFeatureFixtures.buildFeatures(frameCount = n, defaultFlux = 0.0f)

        val res = alignSimple(user, ref)
        assertTrue(res.rhythmLagSaturated)
        assertEquals(0, res.validRhythmPhrases)
        assertEquals(0.0, res.globalRhythmLagMs, 0.0)
        assertEquals(0.0, res.rhythmErrorMeanMs, 0.0)
        assertEquals(0.0, res.rhythmAbsErrorMeanMs, 0.0)
        assertEquals(0.0, res.rhythmErrorSdMs, 0.0)
    }

    @Test
    fun rhythmCrossCorr_plusMinus25LagsSetsSaturatedTrue() {
        val n = 200
        val centers = intArrayOf(60, 130)
        val ref = TestFeatureFixtures.buildFeatures(frameCount = n, sourceType = 1) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers))
        }
        val userPlus25 = TestFeatureFixtures.buildFeatures(frameCount = n) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers, shift = 25.0))
        }
        val userMinus25 = TestFeatureFixtures.buildFeatures(frameCount = n) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers, shift = -25.0))
        }

        assertTrue(alignSimple(userPlus25, ref).rhythmLagSaturated)
        assertTrue(alignSimple(userMinus25, ref).rhythmLagSaturated)
    }

    @Test
    fun rhythmCrossCorr_subFrameParabolicInterpolationAccuracy() {
        val n = 200
        val centers = intArrayOf(40, 95, 150)
        val ref = TestFeatureFixtures.buildFeatures(frameCount = n, sourceType = 1) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers, sigma = 2.5))
        }
        val user = TestFeatureFixtures.buildFeatures(frameCount = n) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers, shift = 3.4, sigma = 2.5))
        }

        val res = alignSimple(user, ref)
        assertFalse(res.rhythmLagSaturated)
        assertEquals(34.0, res.globalRhythmLagMs, 1.5)
    }

    @Test
    fun rhythmCrossCorr_validRhythmPhrasesLessThan2Defense() {
        val n = 120
        val centers = intArrayOf(40, 85)
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = n,
            sourceType = 1,
            phrases = listOf(PhraseBoundary(0, n)),
        ) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers))
        }
        val user = TestFeatureFixtures.buildFeatures(frameCount = n) { f, soa, _, count ->
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, gaussianFlux(f, centers, shift = 5.0))
        }

        val res = alignSimple(user, ref)
        assertFalse(res.rhythmLagSaturated)
        assertEquals(1, res.validRhythmPhrases)
        assertEquals(0.0, res.rhythmErrorSdMs, 0.0)

        val summary = DiagnosisEngine().diagnose(
            DiagnosisInput(
                takeId = "take_single_phrase",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = user,
                tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = n * 10L),
                reference = DiagnosisReferenceInput.Present("song_single", ref),
            )
        )
        assertTrue(summary.priorityIssues.none { it.ruleId == "RHY_HIGH_VARIANCE" })
        assertTrue(summary.timbreOptions.none { it.ruleId == "OPT_GROOVE_LAIDBACK" || it.ruleId == "OPT_GROOVE_AHEAD" })
    }
}
