package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.GuideNote
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.ScoopSpan
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.VibratoSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AuditRegressionAndEdgeCaseTest {
    private val engine = DiagnosisEngine()

    private fun makeInput(
        userFeatures: com.miswolf.domain.contracts.ExtractedFeaturesDto,
        tier0Input: Tier0GuardInput = TestFeatureFixtures.defaultTier0(),
        reference: DiagnosisReferenceInput = DiagnosisReferenceInput.Absent,
        calibration: com.miswolf.domain.contracts.CalibrationProfileDto? = null,
    ): DiagnosisInput = DiagnosisInput(
        takeId = "take-audit-reg",
        createdAtUtc = "2026-12-26T00:00:00Z",
        userFeatures = userFeatures,
        tier0Input = tier0Input,
        reference = reference,
        calibration = calibration,
    )

    @Test
    fun advRefVibratoAndScoopFireAccuratelyWithOctaveShiftAndTuningOffset() {
        // User sings 1 octave below reference (+12 st shift -> octaveShift = +1).
        // Reference has tuningOffsetCent = +25 (+0.25 st).
        val frameCount = 400
        val phrases = listOf(PhraseBoundary(20, 180), PhraseBoundary(220, 380))
        val guideNotes = listOf(
            GuideNote(
                startFrame = 30,
                endFrame = 150,
                targetMidiQ = 72,
                medianMidiF32 = 72.25f,
                meanPitchConf = 0.95f,
                noteFlags = MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE,
            ),
            GuideNote(
                startFrame = 230,
                endFrame = 350,
                targetMidiQ = 72,
                medianMidiF32 = 72.25f,
                meanPitchConf = 0.95f,
                noteFlags = MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE,
            ),
        )
        val refVibSpans = listOf(VibratoSpan(startFrame = 80, endFrame = 140, rateHz = 5.5f, extentCent = 42.0f, noteIndex = 0))
        val refScoopSpans = listOf(ScoopSpan(startFrame = 230, endFrame = 245, depthCent = -60.0f, noteIndex = 1))

        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            tuningOffsetCent = 25.0f,
            defaultF0 = 72.25f,
            guideNotes = guideNotes,
            vibratoSpans = refVibSpans,
            scoopSpans = refScoopSpans,
        )
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            phrases = phrases,
            defaultF0 = 60.25f, // exactly 1 octave below ref 72.25
        )
        val summary = engine.diagnose(
            makeInput(
                userFeatures = user,
                reference = DiagnosisReferenceInput.Present("song-oct", ref),
            )
        )
        assertEquals(1, summary.octaveShift)
        assertTrue(
            "Expected ADV_REF_VIBRATO to fire when octaveShift=+1 and tuningOffset=+25c, got ${summary.expressionAdvice}",
            summary.expressionAdvice.any { it.ruleId == "ADV_REF_VIBRATO" },
        )
        assertTrue(
            "Expected ADV_REF_SCOOP to fire when octaveShift=+1 and tuningOffset=+25c, got ${summary.expressionAdvice}",
            summary.expressionAdvice.any { it.ruleId == "ADV_REF_SCOOP" },
        )
    }

    @Test
    fun rhythmCrossCorrExcludesDecoyLagWithInsufficientVoicedOverlap() {
        // 200-frame phrase:
        // - lag = 0 has 100 voiced frames matching cleanly
        // - lag = +10 has only 5 simultaneous voiced frames with a huge matching spike
        val n = 200
        val phrases = listOf(PhraseBoundary(0, n))
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = n,
            sourceType = 1,
            phrases = phrases,
            defaultFlags = 0,
            defaultFlux = 0.0f,
        ) { f, soa, flags, len ->
            if (f in 30 until 46) {
                flags[f] = MwFrameFlags.FLAG_VOICED.toByte()
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 60.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.RMS_DBFS, f, -18.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.SPECTRAL_FLUX, f, if (f % 4 == 0) 2.0f else 0.5f)
            } else if (f in 160 until 165) {
                flags[f] = MwFrameFlags.FLAG_VOICED.toByte()
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 60.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.RMS_DBFS, f, -18.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.SPECTRAL_FLUX, f, 10.0f)
            }
        }
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = n,
            phrases = phrases,
            defaultFlags = 0,
            defaultFlux = 0.0f,
        ) { f, soa, flags, len ->
            if (f in 30 until 46) {
                flags[f] = MwFrameFlags.FLAG_VOICED.toByte()
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 60.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.RMS_DBFS, f, -18.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.SPECTRAL_FLUX, f, if (f % 4 == 0) 2.0f else 0.5f)
            } else if (f in 170 until 175) {
                flags[f] = MwFrameFlags.FLAG_VOICED.toByte()
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 60.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.RMS_DBFS, f, -18.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.SPECTRAL_FLUX, f, 10.0f)
            }
        }
        val res = CrossTrackAlignment.align(
            user = user,
            ref = DiagnosisReferenceInput.Present("song-decoy", ref),
            alignedPhrases = phrases,
            takeStartFrame = 0,
            alignedLen = n,
            scratch = PhraseStatsScratch(),
        )
        assertFalse("Valid lag=0 must not be invalidated by decoy lag", res.rhythmLagSaturated)
        assertTrue("Expected lag near 0ms, got ${res.globalRhythmLagMs}", abs(res.globalRhythmLagMs) < 5.0)
    }

    @Test
    fun rhythmCrossCorrSurvivesBoundarySpikeCatastrophicCancellation() {
        val n = 200
        val phrases = listOf(PhraseBoundary(0, n))
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = n,
            sourceType = 1,
            phrases = phrases,
        ) { f, soa, _, len ->
            val flux = if (f in 20 until 180 && f % 5 == 0) 3.0f else 0.2f
            TestFeatureFixtures.setCh(soa, len, MwChannel.SPECTRAL_FLUX, f, flux)
        }
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = n,
            phrases = phrases,
        ) { f, soa, _, len ->
            val srcIdx = f - 3
            val flux = if (f == 0) {
                1e8f // Massive boundary spike that would cancel totalU2 without fallback
            } else if (srcIdx in 20 until 180 && srcIdx % 5 == 0) {
                3.0f
            } else {
                0.2f
            }
            TestFeatureFixtures.setCh(soa, len, MwChannel.SPECTRAL_FLUX, f, flux)
        }
        val res = CrossTrackAlignment.align(
            user = user,
            ref = DiagnosisReferenceInput.Present("song-spike", ref),
            alignedPhrases = phrases,
            takeStartFrame = 0,
            alignedLen = n,
            scratch = PhraseStatsScratch(),
        )
        assertFalse("Must survive boundary spike without saturation", res.rhythmLagSaturated)
        assertTrue("Expected lag near +30ms, got ${res.globalRhythmLagMs}", abs(res.globalRhythmLagMs - 30.0) < 5.0)
    }

    @Test
    fun edgeInputsDoNotCrashOrCorruptBounds() {
        // 1. frameCount > 60_000 (safely clamped to MAX_WORK_FLOATS)
        val overUser = TestFeatureFixtures.buildFeatures(
            frameCount = 60_050,
            phrases = listOf(PhraseBoundary(10, 200), PhraseBoundary(59_900, 60_040)),
        )
        val overSummary = engine.diagnose(makeInput(userFeatures = overUser))
        assertEquals(Tier0Status.PASS, overSummary.tier0Status)

        // 2. Empty & inverted phrases in SOLO mode are filtered out cleanly
        val badPhraseUser = TestFeatureFixtures.buildFeatures(
            frameCount = 200,
            phrases = listOf(PhraseBoundary(50, 50), PhraseBoundary(90, 40)),
        )
        val badPhraseSummary = engine.diagnose(makeInput(userFeatures = badPhraseUser))
        assertEquals(Tier0Status.REJECT, badPhraseSummary.tier0Status)
        assertEquals(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, badPhraseSummary.tier0RejectReason)

        // 3. Negative and huge takeStartMediaFrame in KARAOKE mode
        val smallUser = TestFeatureFixtures.buildFeatures(frameCount = 200, phrases = listOf(PhraseBoundary(10, 180)))
        val smallRef = TestFeatureFixtures.buildFeatures(frameCount = 200, sourceType = 1, phrases = listOf(PhraseBoundary(10, 180)))
        val negSummary = engine.diagnose(
            makeInput(
                userFeatures = smallUser,
                reference = DiagnosisReferenceInput.Present("song-neg", smallRef, takeStartMediaFrame = -48_000L),
            )
        )
        assertEquals(Tier0Status.PASS, negSummary.tier0Status)

        val hugeSummary = engine.diagnose(
            makeInput(
                userFeatures = smallUser,
                reference = DiagnosisReferenceInput.Present("song-huge", smallRef, takeStartMediaFrame = Long.MAX_VALUE),
            )
        )
        assertEquals(Tier0Status.REJECT, hugeSummary.tier0Status)
        assertEquals(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, hugeSummary.tier0RejectReason)

        // 4. Non-finite scalar in Tier0GuardInput triggers SYS_NON_FINITE
        val nanTier0 = engine.diagnose(
            makeInput(
                userFeatures = smallUser,
                tier0Input = TestFeatureFixtures.defaultTier0(rawClipRatio = Float.NaN),
            )
        )
        assertEquals(Tier0Status.REJECT, nanTier0.tier0Status)
        assertEquals(Tier0RejectReason.SYS_NON_FINITE, nanTier0.tier0RejectReason)
    }

    @Test
    fun uncalibratedSafetyRulesAreMutuallyExclusivePerPhrase() {
        // 10 phrases: 8 low/mid (58.0) + 2 high (76.0 / 74.4 -> median 75.2).
        // Smoothed p75 = 58.0 and p85 = 58.0..74.4, so both high phrases satisfy >= p75 and >= p85.
        val phrases = (0 until 10).map { idx -> PhraseBoundary(idx * 100, idx * 100 + 90) }
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = 1000,
            phrases = phrases,
            defaultF0 = 58.0f,
        ) { f, soa, flags, len ->
            val inHigh = (f in 800 until 890) || (f in 900 until 990)
            if (f in 700 until 790) {
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 64.0f)
            } else if (inHigh) {
                val pStart = if (f < 900) 800 else 900
                if (f in (pStart + 40) until (pStart + 45)) {
                    flags[f] = 0 // 5-frame dropout
                } else {
                    flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
                    val v = when (f % 3) {
                        0 -> 76.0f
                        1 -> 74.4f
                        else -> 75.2f
                    }
                    TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, v)
                    TestFeatureFixtures.setCh(soa, len, MwChannel.JITTER_PCT, f, 5.0f)
                }
            }
        }
        val summary = engine.diagnose(makeInput(userFeatures = user, calibration = null))
        assertTrue("Expected VOC_STRAIN_HIGH to fire", summary.priorityIssues.any { it.ruleId == "VOC_STRAIN_HIGH" })
        assertFalse(
            "VOC_FALSETTO_PUSH must not double-fire on same uncalibrated phrases as VOC_STRAIN_HIGH",
            summary.priorityIssues.any { it.ruleId == "VOC_FALSETTO_PUSH" },
        )
    }

    @Test
    fun vocFalsettoPushCrossSuppressesHighPitchAndRecordsPrimaryRuleId() {
        val phrases = listOf(
            PhraseBoundary(0, 150),
            PhraseBoundary(160, 310),
            PhraseBoundary(320, 470),
            PhraseBoundary(480, 630),
        )
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = 640,
            sourceType = 1,
            phrases = phrases,
            defaultF0 = 60.0f,
        ) { f, soa, _, len ->
            if (f in 320 until 470 || f in 480 until 630) {
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 74.55f)
            }
        }
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = 640,
            phrases = phrases,
            defaultF0 = 60.0f,
        ) { f, soa, _, len ->
            if (f in 320 until 470 || f in 480 until 630) {
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, if (f % 2 == 0) 74.6f else 73.4f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.CPP_DB, f, 4.0f) // well below falsettoCpp 12.0
                TestFeatureFixtures.setCh(soa, len, MwChannel.JITTER_PCT, f, 1.0f)
                TestFeatureFixtures.setCh(soa, len, MwChannel.SHIMMER_PCT, f, 2.0f)
            }
        }
        val cal = TestFeatureFixtures.defaultCalibration(falsettoP10 = 70.0f, falsettoCpp = 12.0f)
        val summary = engine.diagnose(
            makeInput(
                userFeatures = user,
                reference = DiagnosisReferenceInput.Present("song-fp", ref),
                calibration = cal,
            )
        )
        assertTrue(summary.priorityIssues.any { it.ruleId == "VOC_FALSETTO_PUSH" })
        assertFalse(summary.priorityIssues.any { it.ruleId == "PIT_HIGH_FLAT" })
        val sup = summary.suppressedNotes.firstOrNull { it.ruleId == "PIT_HIGH_FLAT" }
        assertNotNull("Expected suppressedNote for PIT_HIGH_FLAT", sup)
        assertEquals("suppress.strain_root_cause", sup!!.messageKey)
        assertEquals(ParamValue.Str("VOC_FALSETTO_PUSH"), sup.params["primary_rule_id"])
    }

    @Test
    fun pitTailDropKaraokeExcludesRefFalloffFromEligibleDenominator() {
        // Phrases 0 & 1: Ref has intentional fall-off (-60c), user is steady. Excluded from eligible!
        // Phrases 2 & 3: Ref is steady, user drops (-50c). 2/2 = 100% -> song-wide promotion!
        val phrases = listOf(
            PhraseBoundary(0, 100),
            PhraseBoundary(110, 210),
            PhraseBoundary(220, 320),
            PhraseBoundary(330, 430),
        )
        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = 440,
            sourceType = 1,
            phrases = phrases,
            defaultF0 = 60.0f,
        ) { f, soa, _, len ->
            if (f in 85 until 100 || f in 195 until 210) {
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 59.4f) // -60c ref intentional falloff
            }
        }
        val user = TestFeatureFixtures.buildFeatures(
            frameCount = 440,
            phrases = phrases,
            defaultF0 = 60.0f,
        ) { f, soa, _, len ->
            if (f in 305 until 320 || f in 415 until 430) {
                TestFeatureFixtures.setCh(soa, len, MwChannel.F0_MIDI, f, 59.5f) // -50c user drop
            }
        }
        val summary = engine.diagnose(
            makeInput(
                userFeatures = user,
                reference = DiagnosisReferenceInput.Present("song-tail", ref),
            )
        )
        val tailFindings = summary.priorityIssues.filter { it.ruleId == "PIT_TAIL_DROP" }
        assertEquals("2/2 eligible phrases should promote to 1 song-wide finding", 1, tailFindings.size)
        assertTrue(tailFindings.first().isSongWide)
    }

    @Test
    fun adversarialQuickselectProducesExactMedian() {
        val scratch = PhraseStatsScratch()
        val n = 4096
        for (i in 0 until n) {
            scratch.workFloats[i] = (n - 1 - i).toFloat()
        }
        assertEquals(2047.5f, scratch.quickSelectMedian(n), 1e-4f)

        for (i in 0 until n) {
            scratch.workFloats[i] = 42.0f
        }
        assertEquals(42.0f, scratch.quickSelectMedian(n), 1e-4f)
    }
}
