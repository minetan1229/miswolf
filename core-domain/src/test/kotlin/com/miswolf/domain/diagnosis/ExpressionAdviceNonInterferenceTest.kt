package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.GuideNote
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.ScoopSpan
import com.miswolf.domain.contracts.VibratoSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressionAdviceNonInterferenceTest {

    private val engine = DiagnosisEngine()

    @Test
    fun expressionAdvicePresenceDoesNotAlterMetricsIssuesOrSuppressedNotes() {
        val frameCount = 400
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
        )
        val guideNotes = listOf(
            GuideNote(0, 100, 60, MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE, 60.0f, 0.9f),
            GuideNote(100, 200, 62, MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE, 62.0f, 0.9f),
        )

        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 60.0f,
            defaultRms = -20.0f,
            defaultHnr = 14.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                if (f % 100 == 24) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f)
                if (f in 100 until 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 62.0f)
                }
                if (f >= 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CENTROID_HZ, f, 2500.0f)
                }
            },
        )

        val refWithoutSpans = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            guideNotes = guideNotes,
            vibratoSpans = emptyList(),
            scoopSpans = emptyList(),
            defaultF0 = 60.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                if (f % 100 == 20) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f)
                if (f in 100 until 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 62.0f)
                }
                if (f >= 200) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.5f)
                }
            },
        )

        val refWithSpans = com.miswolf.domain.contracts.ExtractedFeaturesDto(
            sourceType = refWithoutSpans.sourceType,
            frameCount = refWithoutSpans.frameCount,
            totalSamples = refWithoutSpans.totalSamples,
            globalValidFlags = refWithoutSpans.globalValidFlags,
            tuningOffsetCent = refWithoutSpans.tuningOffsetCent,
            soaFeatures = refWithoutSpans.soaFeatures,
            frameFlags = refWithoutSpans.frameFlags,
            phraseBoundaries = refWithoutSpans.phraseBoundaries,
            guideNotes = refWithoutSpans.guideNotes,
            vibratoSpans = listOf(VibratoSpan(0, 50, 95, 5.5f, 35.0f)),
            scoopSpans = listOf(ScoopSpan(1, 100, 115, -120.0f)),
        )

        val tier0 = TestFeatureFixtures.defaultTier0(voicedDurationMs = 4000L)
        val cal = TestFeatureFixtures.defaultCalibration(chestHnr = 18.0f)

        val withoutAdvice = engine.diagnose(
            DiagnosisInput(
                takeId = "non_interference_take",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = user,
                tier0Input = tier0,
                reference = DiagnosisReferenceInput.Present("song_1", refWithoutSpans),
                calibration = cal,
            )
        )
        val withAdvice = engine.diagnose(
            DiagnosisInput(
                takeId = "non_interference_take",
                createdAtUtc = "2026-12-26T00:00:00Z",
                userFeatures = user,
                tier0Input = tier0,
                reference = DiagnosisReferenceInput.Present("song_1", refWithSpans),
                calibration = cal,
            )
        )

        assertTrue("expressionAdvice should be empty without ref spans", withoutAdvice.expressionAdvice.isEmpty())
        assertTrue("expressionAdvice should be non-empty with ref spans", withAdvice.expressionAdvice.isNotEmpty())

        assertEquals(withoutAdvice.soloMetrics, withAdvice.soloMetrics)
        assertEquals(withoutAdvice.karaokeMetrics, withAdvice.karaokeMetrics)
        assertEquals(withoutAdvice.priorityIssues, withAdvice.priorityIssues)
        assertEquals(withoutAdvice.timbreOptions, withAdvice.timbreOptions)
        assertEquals(withoutAdvice.suppressedNotes, withAdvice.suppressedNotes)
    }
}
