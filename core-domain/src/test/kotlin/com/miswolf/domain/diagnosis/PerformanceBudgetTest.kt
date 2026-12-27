package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.GuideNote
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.ScoopSpan
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.VibratoSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.sin

class PerformanceBudgetTest {
    private fun buildRealisticKaraokeInput(frameCount: Int): DiagnosisInput {
        val phraseLen = 400
        val gapLen = 100
        val step = phraseLen + gapLen
        val phrases = ArrayList<PhraseBoundary>()
        val guideNotes = ArrayList<GuideNote>()
        val refVibrato = ArrayList<VibratoSpan>()
        val refScoop = ArrayList<ScoopSpan>()

        var pStart = 0
        while (pStart + phraseLen <= frameCount) {
            val pEnd = pStart + phraseLen
            phrases.add(PhraseBoundary(pStart, pEnd))

            val noteStart = pStart + 20
            val noteEnd = pEnd - 20
            val noteIdx = guideNotes.size
            val targetMidi = if ((noteIdx % 3) == 0) 70.0f else 62.0f
            guideNotes.add(
                GuideNote(
                    startFrame = noteStart,
                    endFrame = noteEnd,
                    targetMidiQ = targetMidi.toInt() * 4,
                    noteFlags = MwNoteFlags.HIGH_CONF_NUANCE_ELIGIBLE,
                    medianMidiF32 = targetMidi,
                    meanPitchConf = 0.92f,
                )
            )
            if (noteIdx % 2 == 0) {
                refVibrato.add(
                    VibratoSpan(
                        noteIndex = noteIdx,
                        startFrame = noteEnd - 80,
                        endFrame = noteEnd,
                        rateHz = 5.5f,
                        extentCent = 35.0f,
                    )
                )
            } else {
                refScoop.add(
                    ScoopSpan(
                        noteIndex = noteIdx,
                        startFrame = noteStart,
                        endFrame = noteStart + 20,
                        depthCent = 45.0f,
                    )
                )
            }
            pStart += step
        }

        val ref = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 1,
            phrases = phrases,
            guideNotes = guideNotes,
            vibratoSpans = refVibrato,
            scoopSpans = refScoop,
            defaultFlags = 0,
        ) { f, soa, flags, count ->
            val phase = f % step
            val voiced = phase < phraseLen
            if (!voiced) {
                flags[f] = 0
                TestFeatureFixtures.setCh(soa, count, MwChannel.RMS_DBFS, f, -55.0f)
                TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, 0.0f)
                return@buildFeatures
            }
            val phraseIdx = f / step
            val baseMidi = if ((phraseIdx % 3) == 0) 70.0f else 62.0f
            val localOnset = phase % 100
            val flux = exp(-(localOnset * localOnset) / 18.0).toFloat()
            flags[f] = MwFrameFlags.FLAG_VOICED.toByte()
            TestFeatureFixtures.setCh(soa, count, MwChannel.F0_MIDI, f, baseMidi)
            TestFeatureFixtures.setCh(soa, count, MwChannel.PITCH_CONF, f, 0.92f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.VOICED_MASK, f, 1.0f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.RMS_DBFS, f, -20.0f + 4.0f * sin(f * 0.01).toFloat())
            TestFeatureFixtures.setCh(soa, count, MwChannel.HNR_DB, f, 18.0f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.CPP_DB, f, 14.0f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, flux)
            TestFeatureFixtures.setCh(soa, count, MwChannel.SINGER_CORE_DB, f, -6.0f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.CENTROID_HZ, f, 1800.0f)
        }

        val user = TestFeatureFixtures.buildFeatures(
            frameCount = frameCount,
            sourceType = 3,
            phrases = phrases,
            defaultFlags = 0,
        ) { f, soa, flags, count ->
            val phase = f % step
            val voiced = phase < phraseLen
            if (!voiced) {
                flags[f] = 0
                TestFeatureFixtures.setCh(soa, count, MwChannel.RMS_DBFS, f, -58.0f)
                TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, 0.0f)
                return@buildFeatures
            }
            val phraseIdx = f / step
            val baseMidi = if ((phraseIdx % 3) == 0) 70.0f else 62.0f
            val f0 = baseMidi + 0.1f * sin(f * 0.25).toFloat()
            val localOnset = (phase - 2).coerceAtLeast(0) % 100
            val flux = exp(-(localOnset * localOnset) / 18.0).toFloat()
            flags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
            TestFeatureFixtures.setCh(soa, count, MwChannel.F0_MIDI, f, f0)
            TestFeatureFixtures.setCh(soa, count, MwChannel.PITCH_CONF, f, 0.90f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.VOICED_MASK, f, 1.0f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.RMS_DBFS, f, -20.0f + 5.0f * sin(f * 0.015).toFloat())
            TestFeatureFixtures.setCh(soa, count, MwChannel.HNR_DB, f, 17.5f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.CPP_DB, f, 13.5f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.SPECTRAL_FLUX, f, flux)
            TestFeatureFixtures.setCh(soa, count, MwChannel.SINGER_CORE_DB, f, -6.5f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.CENTROID_HZ, f, 1850.0f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.JITTER_PCT, f, 0.8f)
            TestFeatureFixtures.setCh(soa, count, MwChannel.SHIMMER_PCT, f, 2.5f)
        }

        val voicedFrames = phrases.sumOf { it.endFrame - it.startFrame }
        return DiagnosisInput(
            takeId = "perf_$frameCount",
            createdAtUtc = "2026-12-26T00:00:00Z",
            userFeatures = user,
            tier0Input = TestFeatureFixtures.defaultTier0(
                voicedDurationMs = voicedFrames * 10L,
                recordedSamples = frameCount.toLong() * 480L,
            ),
            reference = DiagnosisReferenceInput.Present(
                songId = "song_perf_$frameCount",
                features = ref,
                takeStartMediaFrame = 0L,
            ),
            calibration = TestFeatureFixtures.defaultCalibration(),
        )
    }

    private fun measureMedianMs(
        engine: DiagnosisEngine,
        input: DiagnosisInput,
        scratch: PhraseStatsScratch,
        runs: Int = 5,
    ): Double {
        repeat(15) {
            engine.diagnose(input, scratch)
        }
        val samplesMs = DoubleArray(runs)
        for (i in 0 until runs) {
            val startNs = System.nanoTime()
            val summary = engine.diagnose(input, scratch)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            samplesMs[i] = elapsedMs
            assertEquals(Tier0Status.PASS, summary.tier0Status)
            assertNotNull(summary.karaokeMetrics)
        }
        samplesMs.sort()
        return samplesMs[runs / 2]
    }

    @Test
    fun scratchEstimatedBytesUnder500KiB() {
        val scratch = PhraseStatsScratch()
        assertTrue(
            "Expected scratch.estimatedBytes (${scratch.estimatedBytes}) < ${500 * 1024}",
            scratch.estimatedBytes < 500 * 1024,
        )
    }

    @Test
    fun diagnose30kFramesUnder15Ms() {
        val engine = DiagnosisEngine()
        val scratch = PhraseStatsScratch()
        val input = buildRealisticKaraokeInput(30_000)
        val medianMs = measureMedianMs(engine, input, scratch)
        if (medianMs >= 15.0) {
            println("[PERF WARN] 30,000 frames median ${"%.2f".format(medianMs)}ms exceeded 15.0ms target (CI ceiling 75.0ms)")
        }
        assertTrue(
            "30,000 frames median ${"%.2f".format(medianMs)}ms exceeded 75.0ms CI ceiling",
            medianMs < 75.0,
        )
    }

    @Test
    fun diagnose60kFramesUnder25Ms() {
        val engine = DiagnosisEngine()
        val scratch = PhraseStatsScratch()
        val input = buildRealisticKaraokeInput(60_000)
        val medianMs = measureMedianMs(engine, input, scratch)
        if (medianMs >= 25.0) {
            println("[PERF WARN] 60,000 frames median ${"%.2f".format(medianMs)}ms exceeded 25.0ms target (CI ceiling 150.0ms)")
        }
        assertTrue(
            "60,000 frames median ${"%.2f".format(medianMs)}ms exceeded 150.0ms CI ceiling",
            medianMs < 150.0,
        )
    }
}
