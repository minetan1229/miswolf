package com.miswolf.app.diagnosis

import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.domain.contracts.CalibrationProfileDto
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.diagnosis.DiagnosisEngine
import com.miswolf.domain.diagnosis.DiagnosisInput
import com.miswolf.domain.diagnosis.DiagnosisReferenceInput
import com.miswolf.domain.diagnosis.PhraseStatsScratch
import com.miswolf.domain.diagnosis.Tier0GuardInput

/**
 * Result of running the pure-Kotlin diagnosis analysis and waveform downsampling pipeline.
 */
data class DiagnosisPipelineResult(
    val summary: DiagnosisSummaryDto,
    val waveformPeaks: FloatArray,
    val elapsedMs: Long,
)

/**
 * Coordinates [DiagnosisEngine] execution and waveform peak downsampling without
 * any Android/Compose dependencies.
 */
class DiagnosisAnalysisPipeline(
    private val engine: DiagnosisEngine = DiagnosisEngine(),
) {
    private val scratch = PhraseStatsScratch()
    private val lock = Any()

    /**
     * Production entry point requiring measured [tier0Input] without silent default substitution.
     */
    fun analyzeStrict(
        userFeatures: ExtractedFeaturesDto,
        tier0Input: Tier0GuardInput,
        refFeatures: ExtractedFeaturesDto? = null,
        rmsDbfs100fps: FloatArray = FloatArray(0),
        waveformWidth: Int = 1024,
        takeId: String = "take_analysis",
        songId: String? = null,
        createdAtUtc: String = "1970-01-01T00:00:00Z",
        takeStartMediaFrame: Long = 0L,
        calibration: CalibrationProfileDto? = null,
    ): DiagnosisPipelineResult = analyze(
        userFeatures = userFeatures,
        refFeatures = refFeatures,
        rmsDbfs100fps = rmsDbfs100fps,
        waveformWidth = waveformWidth,
        takeId = takeId,
        songId = songId,
        createdAtUtc = createdAtUtc,
        takeStartMediaFrame = takeStartMediaFrame,
        tier0Input = tier0Input,
        calibration = calibration,
    )

    fun analyze(
        userFeatures: ExtractedFeaturesDto,
        refFeatures: ExtractedFeaturesDto? = null,
        rmsDbfs100fps: FloatArray = FloatArray(0),
        waveformWidth: Int = 1024,
        takeId: String = "take_analysis",
        songId: String? = null,
        createdAtUtc: String = "1970-01-01T00:00:00Z",
        takeStartMediaFrame: Long = 0L,
        tier0Input: Tier0GuardInput? = null,
        calibration: CalibrationProfileDto? = null,
    ): DiagnosisPipelineResult {
        val startNs = System.nanoTime()

        val resolvedTier0 = tier0Input ?: run {
            var voicedFrames = 0
            val flags = userFeatures.frameFlags
            val frameCount = minOf(userFeatures.frameCount, flags.size)
            for (i in 0 until frameCount) {
                if ((flags[i].toInt() and MwFrameFlags.FLAG_VOICED) != 0) {
                    voicedFrames++
                }
            }
            Tier0GuardInput(
                recordedSamples = userFeatures.totalSamples,
                discontinuitySamples = 0L,
                nonFiniteCount = 0L,
                voicedDurationMs = voicedFrames * 10L,
                rawClipRatio = 0.0f,
                clipRatioVoiced = 0.0f,
                agcSuspected = false,
                hpfSuspected = false,
                noiseFloorDbfs = -60.0f,
                floorClampRatio = 0.0f,
                isBtMic = false,
            )
        }

        val reference = if (refFeatures != null) {
            DiagnosisReferenceInput.Present(
                songId = songId ?: "ref_track",
                features = refFeatures,
                takeStartMediaFrame = takeStartMediaFrame,
            )
        } else {
            DiagnosisReferenceInput.Absent
        }

        val input = DiagnosisInput(
            takeId = takeId,
            createdAtUtc = createdAtUtc,
            userFeatures = userFeatures,
            tier0Input = resolvedTier0,
            reference = reference,
            calibration = calibration,
        )

        val summary = synchronized(lock) {
            engine.diagnose(input, scratch)
        }
        val peaks = SingCanvasFrameState.computeWaveformPeaks(rmsDbfs100fps, waveformWidth)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        return DiagnosisPipelineResult(
            summary = summary,
            waveformPeaks = peaks,
            elapsedMs = elapsedMs,
        )
    }
}
