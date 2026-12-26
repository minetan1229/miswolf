package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SoloMetricsDto
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Tier0GuardTest {
    private val defaultPhrases = listOf(PhraseBoundary(0, 500))

    private fun soloInput(
        tier0: Tier0GuardInput,
        phrases: List<PhraseBoundary> = defaultPhrases,
        defaultRms: Float = -20.0f,
    ): DiagnosisInput = DiagnosisInput(
        takeId = "take_t0",
        createdAtUtc = "2026-12-26T00:00:00Z",
        userFeatures = TestFeatureFixtures.buildFeatures(
            frameCount = 500,
            phrases = phrases,
            defaultRms = defaultRms,
            defaultFlags = MwFrameFlags.FLAG_VOICED,
        ),
        tier0Input = tier0,
        reference = DiagnosisReferenceInput.Absent,
    )

    @Test
    fun evaluationOrder_nonFiniteBeatsAllOtherRejects() {
        val input = soloInput(
            tier0 = TestFeatureFixtures.defaultTier0(
                nonFiniteCount = 1L,
                rawClipRatio = 0.05f,
                discontinuitySamples = 20_000L,
                voicedDurationMs = 100L,
                clipRatioVoiced = 0.05f,
            ),
            phrases = emptyList(),
        )
        val result = Tier0Guard.evaluate(input, emptyList(), -20.0f)
        assertEquals(Tier0Status.REJECT, result.status)
        assertEquals(Tier0RejectReason.SYS_NON_FINITE, result.rejectReason)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun evaluationOrder_rawClipBeatsDiscontinuityInsufficientAndVoicedClip() {
        val input = soloInput(
            tier0 = TestFeatureFixtures.defaultTier0(
                nonFiniteCount = 0L,
                rawClipRatio = 0.01f,
                discontinuitySamples = 20_000L,
                voicedDurationMs = 100L,
                clipRatioVoiced = 0.05f,
            ),
            phrases = emptyList(),
        )
        val result = Tier0Guard.evaluate(input, emptyList(), -20.0f)
        assertEquals(Tier0Status.REJECT, result.status)
        assertEquals(Tier0RejectReason.SYS_CLIPPING, result.rejectReason)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun evaluationOrder_discontinuityBeatsInsufficientAndVoicedClip() {
        val input = soloInput(
            tier0 = TestFeatureFixtures.defaultTier0(
                nonFiniteCount = 0L,
                rawClipRatio = 0.0099f,
                discontinuitySamples = 9601L,
                voicedDurationMs = 100L,
                clipRatioVoiced = 0.05f,
            ),
            phrases = emptyList(),
        )
        val result = Tier0Guard.evaluate(input, emptyList(), -20.0f)
        assertEquals(Tier0Status.REJECT, result.status)
        assertEquals(Tier0RejectReason.SYS_DISCONTINUITY_REJECT, result.rejectReason)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun evaluationOrder_insufficientVoicedBeatsVoicedClip() {
        val input = soloInput(
            tier0 = TestFeatureFixtures.defaultTier0(
                nonFiniteCount = 0L,
                rawClipRatio = 0.0049f,
                discontinuitySamples = 0L,
                voicedDurationMs = 499L,
                clipRatioVoiced = 0.05f,
            ),
        )
        val result = Tier0Guard.evaluate(input, defaultPhrases, -20.0f)
        assertEquals(Tier0Status.REJECT, result.status)
        assertEquals(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, result.rejectReason)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun rawClipRatioBoundaries() {
        val pass = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(rawClipRatio = 0.0049f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.PASS, pass.status)
        assertTrue(pass.warnings.isEmpty())

        val warnLow = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(rawClipRatio = 0.005f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, warnLow.status)
        assertEquals(listOf(Tier0Warning.SYS_CLIP_WARN), warnLow.warnings)

        val warnHigh = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(rawClipRatio = 0.0099f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, warnHigh.status)
        assertEquals(listOf(Tier0Warning.SYS_CLIP_WARN), warnHigh.warnings)

        val reject = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(rawClipRatio = 0.01f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.REJECT, reject.status)
        assertEquals(Tier0RejectReason.SYS_CLIPPING, reject.rejectReason)
        assertTrue(reject.warnings.isEmpty())
    }

    @Test
    fun discontinuitySampleCountBoundaries() {
        val pass = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    voicedDurationMs = 5000L,
                    discontinuitySamples = 2400L,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.PASS, pass.status)
        assertTrue(pass.warnings.isEmpty())

        val warnLow = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    voicedDurationMs = 5000L,
                    discontinuitySamples = 2401L,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, warnLow.status)
        assertEquals(listOf(Tier0Warning.SYS_DISCONTINUITY_WARN), warnLow.warnings)

        val warnHigh = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    voicedDurationMs = 5000L,
                    discontinuitySamples = 9600L,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, warnHigh.status)
        assertEquals(listOf(Tier0Warning.SYS_DISCONTINUITY_WARN), warnHigh.warnings)

        val reject = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    voicedDurationMs = 5000L,
                    discontinuitySamples = 9601L,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.REJECT, reject.status)
        assertEquals(Tier0RejectReason.SYS_DISCONTINUITY_REJECT, reject.rejectReason)
    }

    @Test
    fun discontinuityRatioFloatingPointBoundary() {
        // voicedDurationMs = 1000L => voicedSamples = 48_000L; 2400 / 48000 = 0.05 (exact, not > 0.05)
        val atRatio = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    voicedDurationMs = 1000L,
                    discontinuitySamples = 2400L,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.PASS, atRatio.status)
        assertTrue(atRatio.warnings.isEmpty())

        // 2401 / 48000 = 0.05002083... > 0.05 => REJECT even though 2401 <= 9600
        val overRatio = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    voicedDurationMs = 1000L,
                    discontinuitySamples = 2401L,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.REJECT, overRatio.status)
        assertEquals(Tier0RejectReason.SYS_DISCONTINUITY_REJECT, overRatio.rejectReason)
        assertTrue(overRatio.warnings.isEmpty())
    }

    @Test
    fun voicedDurationAndEmptyPhrasesBoundaries() {
        val reject499 = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(voicedDurationMs = 499L)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.REJECT, reject499.status)
        assertEquals(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, reject499.rejectReason)

        val pass500 = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(voicedDurationMs = 500L)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.PASS, pass500.status)
        assertNull(pass500.rejectReason)

        val rejectEmptyPhrases = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(voicedDurationMs = 5000L), phrases = emptyList()),
            emptyList(),
            -20.0f,
        )
        assertEquals(Tier0Status.REJECT, rejectEmptyPhrases.status)
        assertEquals(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, rejectEmptyPhrases.rejectReason)
    }

    @Test
    fun clipRatioVoicedBoundariesAndWarningDeduplication() {
        val pass = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(clipRatioVoiced = 0.0099f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.PASS, pass.status)
        assertTrue(pass.warnings.isEmpty())

        val warn = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(clipRatioVoiced = 0.01f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, warn.status)
        assertEquals(listOf(Tier0Warning.SYS_CLIP_WARN), warn.warnings)

        val dedup = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    rawClipRatio = 0.005f,
                    clipRatioVoiced = 0.01f,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, dedup.status)
        assertEquals(listOf(Tier0Warning.SYS_CLIP_WARN), dedup.warnings)

        val reject = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(clipRatioVoiced = 0.02f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.REJECT, reject.status)
        assertEquals(Tier0RejectReason.SYS_CLIPPING, reject.rejectReason)
    }

    @Test
    fun snrAndEnvironmentWarningsFixedOrder() {
        val snrWarn = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(noiseFloorDbfs = -34.9f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, snrWarn.status)
        assertEquals(listOf(Tier0Warning.SYS_HIGH_NOISE), snrWarn.warnings)

        val snrPass = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(noiseFloorDbfs = -35.0f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.PASS, snrPass.status)
        assertTrue(snrPass.warnings.isEmpty())

        val floorClampPass = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(floorClampRatio = 0.7999f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.PASS, floorClampPass.status)

        val floorClampWarn = Tier0Guard.evaluate(
            soloInput(TestFeatureFixtures.defaultTier0(floorClampRatio = 0.80f)),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, floorClampWarn.status)
        assertEquals(listOf(Tier0Warning.SYS_FLOOR_CLAMP_WARN), floorClampWarn.warnings)

        val allStep6 = Tier0Guard.evaluate(
            soloInput(
                TestFeatureFixtures.defaultTier0(
                    noiseFloorDbfs = -34.9f,
                    agcSuspected = true,
                    hpfSuspected = true,
                    isBtMic = true,
                    floorClampRatio = 0.80f,
                )
            ),
            defaultPhrases,
            -20.0f,
        )
        assertEquals(Tier0Status.WARN, allStep6.status)
        assertEquals(
            listOf(
                Tier0Warning.SYS_HIGH_NOISE,
                Tier0Warning.SYS_AGC_SUSPECTED,
                Tier0Warning.SYS_HPF_SUSPECTED,
                Tier0Warning.SYS_BT_MIC,
                Tier0Warning.SYS_FLOOR_CLAMP_WARN,
            ),
            allStep6.warnings,
        )
    }

    @Test
    fun rejectReturnsExactFixedEmptySummaryDto() {
        val engine = DiagnosisEngine()
        val refFeatures = TestFeatureFixtures.buildFeatures(frameCount = 500, sourceType = 1)
        val input = DiagnosisInput(
            takeId = "take_reject_karaoke",
            createdAtUtc = "2026-12-26T00:00:00Z",
            userFeatures = TestFeatureFixtures.buildFeatures(frameCount = 500),
            tier0Input = TestFeatureFixtures.defaultTier0(
                voicedDurationMs = 1234L,
                nonFiniteCount = 2L,
                rawClipRatio = 0.008f,
                agcSuspected = true,
            ),
            reference = DiagnosisReferenceInput.Present(
                songId = "song_001",
                features = refFeatures,
                takeStartMediaFrame = 4800L,
            ),
        )

        val summary = engine.diagnose(input)
        assertEquals(1, summary.schemaVersion)
        assertEquals("take_reject_karaoke", summary.takeId)
        assertEquals("song_001", summary.songId)
        assertEquals("2026-12-26T00:00:00Z", summary.createdAtUtc)
        assertEquals(SingingMode.KARAOKE, summary.mode)
        assertEquals(BaselineSource.FALLBACK, summary.baselineSource)
        assertEquals(Tier0Status.REJECT, summary.tier0Status)
        assertEquals(Tier0RejectReason.SYS_NON_FINITE, summary.tier0RejectReason)
        assertTrue(summary.tier0Warnings.isEmpty())
        assertEquals(0, summary.octaveShift)
        assertEquals(4800L, summary.takeStartMediaFrame)
        assertEquals(
            SoloMetricsDto(
                voicedDurationMs = 1234L,
                pitchStabilityScore = 0.0,
                dynamicsRangeDb = 0.0,
                snrDb = 0.0,
            ),
            summary.soloMetrics,
        )
        assertNull(summary.karaokeMetrics)
        assertTrue(summary.priorityIssues.isEmpty())
        assertTrue(summary.timbreOptions.isEmpty())
        assertTrue(summary.expressionAdvice.isEmpty())
        assertTrue(summary.suppressedNotes.isEmpty())
    }
}
