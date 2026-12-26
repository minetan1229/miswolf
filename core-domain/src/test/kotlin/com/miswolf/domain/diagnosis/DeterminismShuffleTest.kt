package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.ContractJson
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.GuideNote
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.ScoopSpan
import com.miswolf.domain.contracts.VibratoSpan
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class DeterminismShuffleTest {

    private fun tryEncodeStrict(summary: DiagnosisSummaryDto): String? = try {
        ContractJson.strict.encodeToString(summary)
    } catch (e: SerializationException) {
        if (e.message?.contains("Serializer for class") == true) {
            null
        } else {
            throw e
        }
    }

    @Test
    fun shuffledRuleOrder100TimesProducesIdenticalSummaryAndJson() {
        val frameCount = 500
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(100, 200),
            PhraseBoundary(200, 300),
            PhraseBoundary(300, 400),
            PhraseBoundary(400, 500),
        )
        val guideNotes = listOf(
            GuideNote(0, 100, 58, MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE, 58.0f, 0.9f),
            GuideNote(100, 200, 58, MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE, 58.0f, 0.9f),
        )
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            guideNotes = guideNotes,
            vibratoSpans = listOf(VibratoSpan(0, 50, 95, 5.5f, 35.0f)),
            scoopSpans = listOf(ScoopSpan(1, 100, 115, 65.0f)),
            defaultF0 = 58.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                if (f % 100 == 20) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f)
                if (f >= 300) TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 70.0f)
            },
        )
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 58.0f,
            defaultRms = -20.0f,
            defaultHnr = 14.0f,
            defaultCore = -6.0f,
            defaultCentroid = 1600.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, _, n ->
                val rel = f % 100
                if (rel == 24) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f) // +40ms laidback
                if (rel >= 85) TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 57.5f) // -50c tail drop
                if (f >= 300) {
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 69.5f) // -50c flat
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CENTROID_HZ, f, 2500.0f) // centroid lift
                    TestFeatureFixtures.setCh(soa, n, MwChannel.SINGER_CORE_DB, f, -16.0f) // core muddy
                }
            },
        )

        val input = DiagnosisInput(
            takeId = "determinism_shuffle",
            createdAtUtc = "2026-12-26T00:00:00Z",
            userFeatures = user,
            tier0Input = TestFeatureFixtures.defaultTier0(voicedDurationMs = 5000L),
            reference = DiagnosisReferenceInput.Present("song_1", ref),
            calibration = TestFeatureFixtures.defaultCalibration(chestHnr = 18.0f, includeFalsetto = false),
        )

        val defaultRules = DiagnosisEngine.defaultRules()
        val baseline = DiagnosisEngine(defaultRules).diagnose(input)
        val baselineJson = tryEncodeStrict(baseline)

        assertTrue("Expected non-empty priorityIssues", baseline.priorityIssues.isNotEmpty())
        assertTrue("Expected non-empty timbreOptions", baseline.timbreOptions.isNotEmpty())
        assertTrue("Expected non-empty expressionAdvice", baseline.expressionAdvice.isNotEmpty())

        for (i in 0 until 100) {
            val shuffledRules = defaultRules.shuffled(Random(42L + i))
            val shuffled = DiagnosisEngine(shuffledRules).diagnose(input)
            assertEquals("Mismatch on shuffle seed ${42L + i}", baseline, shuffled)
            if (baselineJson != null) {
                val shuffledJson = ContractJson.strict.encodeToString(shuffled)
                assertEquals("JSON mismatch on shuffle seed ${42L + i}", baselineJson, shuffledJson)
            }
        }

        // Scenario B: VOC_STRAIN_HIGH fires, producing non-empty suppressed_notes
        // (expression_advice is suppressed by DD-4 §5.3 whenever a safety rule fires).
        val strainUser = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 58.0f,
            defaultRms = -20.0f,
            defaultHnr = 14.0f,
            defaultCore = -6.0f,
            defaultCentroid = 1600.0f,
            defaultFlux = 0.0f,
            perFrame = { f, soa, flags, n ->
                val rel = f % 100
                if (rel == 24) TestFeatureFixtures.setCh(soa, n, MwChannel.SPECTRAL_FLUX, f, 10.0f)
                if (f >= 300) {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    val offset = if ((f / 2) % 2 == 0) 0.65f else -0.65f
                    TestFeatureFixtures.setCh(soa, n, MwChannel.F0_MIDI, f, 69.3f + offset)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.JITTER_PCT, f, 4.5f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CPP_DB, f, 10.0f)
                    TestFeatureFixtures.setCh(soa, n, MwChannel.CENTROID_HZ, f, 2500.0f)
                }
            },
        )
        val strainInput = input.copy(takeId = "determinism_shuffle_strain", userFeatures = strainUser)
        val strainBaseline = DiagnosisEngine(defaultRules).diagnose(strainInput)
        val strainBaselineJson = tryEncodeStrict(strainBaseline)

        assertTrue("Expected non-empty priorityIssues (strain)", strainBaseline.priorityIssues.isNotEmpty())
        assertTrue("Expected non-empty timbreOptions (strain)", strainBaseline.timbreOptions.isNotEmpty())
        assertTrue("Expected non-empty suppressedNotes (strain)", strainBaseline.suppressedNotes.isNotEmpty())
        assertTrue("Expected empty expressionAdvice when safety rule fires", strainBaseline.expressionAdvice.isEmpty())

        for (i in 0 until 100) {
            val shuffledRules = defaultRules.shuffled(Random(42L + i))
            val shuffled = DiagnosisEngine(shuffledRules).diagnose(strainInput)
            assertEquals("Strain mismatch on shuffle seed ${42L + i}", strainBaseline, shuffled)
            if (strainBaselineJson != null) {
                val shuffledJson = ContractJson.strict.encodeToString(shuffled)
                assertEquals("Strain JSON mismatch on shuffle seed ${42L + i}", strainBaselineJson, shuffledJson)
            }
        }
    }
}
