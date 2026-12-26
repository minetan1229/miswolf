package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.CalibrationProfileDto
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.GuideNote
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.ScoopSpan
import com.miswolf.domain.contracts.VibratoSpan
import com.miswolf.domain.contracts.VoiceBaselineDto

internal object TestFeatureFixtures {
    fun buildFeatures(
        frameCount: Int,
        sourceType: Int = 3,
        tuningOffsetCent: Float = 0.0f,
        phrases: List<PhraseBoundary> = listOf(PhraseBoundary(0, frameCount)),
        guideNotes: List<GuideNote> = emptyList(),
        vibratoSpans: List<VibratoSpan> = emptyList(),
        scoopSpans: List<ScoopSpan> = emptyList(),
        defaultF0: Float = 60.0f,
        defaultRms: Float = -20.0f,
        defaultHnr: Float = 18.0f,
        defaultCpp: Float = 14.0f,
        defaultCore: Float = -6.0f,
        defaultCentroid: Float = 1600.0f,
        defaultFlux: Float = 0.5f,
        defaultFlags: Int = MwFrameFlags.FLAG_VOICED,
        perFrame: ((f: Int, soa: FloatArray, flags: ByteArray, n: Int) -> Unit)? = null,
    ): ExtractedFeaturesDto {
        val soa = FloatArray(MwChannel.NUM_CHANNELS * frameCount)
        val flags = ByteArray(frameCount)
        for (f in 0 until frameCount) {
            val fl = defaultFlags
            val voiced = (fl and MwFrameFlags.FLAG_VOICED) != 0
            flags[f] = fl.toByte()
            soa[MwChannel.F0_MIDI * frameCount + f] = if (voiced) defaultF0 else 0.0f
            soa[MwChannel.PITCH_CONF * frameCount + f] = if (voiced) 0.9f else 0.0f
            soa[MwChannel.VOICED_MASK * frameCount + f] = if (voiced) 1.0f else 0.0f
            soa[MwChannel.RMS_DBFS * frameCount + f] = defaultRms
            soa[MwChannel.HNR_DB * frameCount + f] = if (voiced) defaultHnr else 0.0f
            soa[MwChannel.CPP_DB * frameCount + f] = if (voiced) defaultCpp else 0.0f
            soa[MwChannel.SPECTRAL_FLUX * frameCount + f] = defaultFlux
            soa[MwChannel.SINGER_CORE_DB * frameCount + f] = if (voiced) defaultCore else 0.0f
            soa[MwChannel.CENTROID_HZ * frameCount + f] = if (voiced) defaultCentroid else 0.0f
            soa[MwChannel.H1_H2_DB * frameCount + f] = 0.0f
            soa[MwChannel.JITTER_PCT * frameCount + f] = 0.0f
            soa[MwChannel.SHIMMER_PCT * frameCount + f] = 0.0f
            perFrame?.invoke(f, soa, flags, frameCount)
        }
        return ExtractedFeaturesDto(
            sourceType = sourceType,
            frameCount = frameCount,
            totalSamples = frameCount.toLong() * 480L + 2048L,
            globalValidFlags = if (sourceType != 3) 3 else 0,
            tuningOffsetCent = tuningOffsetCent,
            soaFeatures = soa,
            frameFlags = flags,
            phraseBoundaries = phrases,
            guideNotes = guideNotes,
            vibratoSpans = vibratoSpans,
            scoopSpans = scoopSpans,
        )
    }

    fun defaultTier0(
        voicedDurationMs: Long = 5000L,
        recordedSamples: Long = 240_000L,
        discontinuitySamples: Long = 0L,
        nonFiniteCount: Long = 0L,
        rawClipRatio: Float = 0.0f,
        clipRatioVoiced: Float = 0.0f,
        agcSuspected: Boolean = false,
        hpfSuspected: Boolean = false,
        noiseFloorDbfs: Float = -60.0f,
        floorClampRatio: Float = 0.0f,
        isBtMic: Boolean = false,
    ): Tier0GuardInput = Tier0GuardInput(
        recordedSamples = recordedSamples,
        discontinuitySamples = discontinuitySamples,
        nonFiniteCount = nonFiniteCount,
        voicedDurationMs = voicedDurationMs,
        rawClipRatio = rawClipRatio,
        clipRatioVoiced = clipRatioVoiced,
        agcSuspected = agcSuspected,
        hpfSuspected = hpfSuspected,
        noiseFloorDbfs = noiseFloorDbfs,
        floorClampRatio = floorClampRatio,
        isBtMic = isBtMic,
    )

    fun defaultCalibration(
        chestF0Median: Float = 56.0f,
        chestHnr: Float = 18.0f,
        chestCpp: Float = 14.0f,
        chestRms: Float = -20.0f,
        includeFalsetto: Boolean = true,
        falsettoP10: Float = 70.0f,
        falsettoHnr: Float = 15.0f,
        falsettoCpp: Float = 12.0f,
        falsettoRms: Float = -24.0f,
    ): CalibrationProfileDto = CalibrationProfileDto(
        schemaVersion = 1,
        routeFingerprint = "test_mic_48000",
        calibratedAtUtc = "2026-12-25T14:20:00Z",
        noiseFloorDbfs = -60.0f,
        floorClampRatio = 0.0f,
        latencyOffsetSamples = 0L,
        chestBaseline = VoiceBaselineDto(
            f0MedianMidi = chestF0Median,
            f0P10Midi = chestF0Median - 3.0f,
            f0P90Midi = chestF0Median + 3.0f,
            hnrMedianDb = chestHnr,
            cppMedianDb = chestCpp,
            h1H2MedianDb = 2.5f,
            rmsMedianDbfs = chestRms,
            voicedDurationMs = 2500L,
        ),
        falsettoBaseline = if (includeFalsetto) {
            VoiceBaselineDto(
                f0MedianMidi = falsettoP10 + 2.0f,
                f0P10Midi = falsettoP10,
                f0P90Midi = falsettoP10 + 5.0f,
                hnrMedianDb = falsettoHnr,
                cppMedianDb = falsettoCpp,
                h1H2MedianDb = null,
                rmsMedianDbfs = falsettoRms,
                voicedDurationMs = 2200L,
            )
        } else {
            null
        },
    )

    fun setCh(soa: FloatArray, frameCount: Int, ch: Int, f: Int, value: Float) {
        soa[ch * frameCount + f] = value
    }
}
