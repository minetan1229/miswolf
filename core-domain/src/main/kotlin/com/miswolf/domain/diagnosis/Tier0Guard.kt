package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SoloMetricsDto
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning

object Tier0Guard {
    private const val RAW_CLIP_REJECT_THRESHOLD = 0.01f
    private const val RAW_CLIP_WARN_THRESHOLD = 0.005f
    private const val VOICED_CLIP_REJECT_THRESHOLD = 0.02f
    private const val VOICED_CLIP_WARN_THRESHOLD = 0.01f
    private const val DISCONTINUITY_REJECT_SAMPLES = 9600L
    private const val DISCONTINUITY_WARN_SAMPLES = 2400L
    private const val DISCONTINUITY_REJECT_RATIO = 0.05
    private const val MIN_VOICED_DURATION_MS = 500L
    private const val SAMPLES_PER_MS_48K = 48.0
    private const val LOW_SNR_WARN_THRESHOLD_DB = 15.0
    private const val FLOOR_CLAMP_WARN_THRESHOLD = 0.80f

    fun evaluate(
        input: DiagnosisInput,
        alignedPhrases: List<PhraseBoundary>,
        voicedRmsMedianDbfs: Float,
    ): Tier0EvaluationResult {
        val tier0Input = input.tier0Input
        val warnings = LinkedHashSet<Tier0Warning>()

        // 1. Non-finite detection (count or scalar guard inputs)
        if (tier0Input.nonFiniteCount > 0L ||
            !tier0Input.rawClipRatio.isFinite() ||
            !tier0Input.clipRatioVoiced.isFinite() ||
            !tier0Input.noiseFloorDbfs.isFinite() ||
            !tier0Input.floorClampRatio.isFinite() ||
            !voicedRmsMedianDbfs.isFinite()
        ) {
            return reject(Tier0RejectReason.SYS_NON_FINITE, voicedRmsMedianDbfs)
        }

        // 2. Raw clip ratio
        if (tier0Input.rawClipRatio >= RAW_CLIP_REJECT_THRESHOLD) {
            return reject(Tier0RejectReason.SYS_CLIPPING, voicedRmsMedianDbfs)
        } else if (tier0Input.rawClipRatio >= RAW_CLIP_WARN_THRESHOLD) {
            warnings.add(Tier0Warning.SYS_CLIP_WARN)
        }

        // 3. Discontinuity samples and ratio (guard 0-voiced duration to avoid dividing by 1.0)
        val discontinuityRatio = if (tier0Input.voicedDurationMs > 0L) {
            val voicedSamples = tier0Input.voicedDurationMs.toDouble() * SAMPLES_PER_MS_48K
            tier0Input.discontinuitySamples.toDouble() / voicedSamples
        } else {
            0.0
        }
        if (tier0Input.discontinuitySamples > DISCONTINUITY_REJECT_SAMPLES ||
            discontinuityRatio > DISCONTINUITY_REJECT_RATIO
        ) {
            return reject(Tier0RejectReason.SYS_DISCONTINUITY_REJECT, voicedRmsMedianDbfs)
        }
        if (tier0Input.discontinuitySamples > DISCONTINUITY_WARN_SAMPLES) {
            warnings.add(Tier0Warning.SYS_DISCONTINUITY_WARN)
        }

        // 4. Voiced duration and phrase availability
        if (tier0Input.voicedDurationMs < MIN_VOICED_DURATION_MS || alignedPhrases.isEmpty()) {
            return reject(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, voicedRmsMedianDbfs)
        }

        // 5. Voiced clip ratio
        if (tier0Input.clipRatioVoiced >= VOICED_CLIP_REJECT_THRESHOLD) {
            return reject(Tier0RejectReason.SYS_CLIPPING, voicedRmsMedianDbfs)
        } else if (tier0Input.clipRatioVoiced >= VOICED_CLIP_WARN_THRESHOLD) {
            warnings.add(Tier0Warning.SYS_CLIP_WARN)
        }

        // 6. Environment & OS processing warnings (multi-fire, fixed order)
        val snrDb = voicedRmsMedianDbfs.toDouble() - tier0Input.noiseFloorDbfs.toDouble()
        if (snrDb < LOW_SNR_WARN_THRESHOLD_DB) {
            warnings.add(Tier0Warning.SYS_HIGH_NOISE)
        }
        if (tier0Input.agcSuspected) {
            warnings.add(Tier0Warning.SYS_AGC_SUSPECTED)
        }
        if (tier0Input.hpfSuspected) {
            warnings.add(Tier0Warning.SYS_HPF_SUSPECTED)
        }
        if (tier0Input.isBtMic) {
            warnings.add(Tier0Warning.SYS_BT_MIC)
        }
        if (tier0Input.floorClampRatio >= FLOOR_CLAMP_WARN_THRESHOLD) {
            warnings.add(Tier0Warning.SYS_FLOOR_CLAMP_WARN)
        }

        val warningList = warnings.toList()
        return Tier0EvaluationResult(
            status = if (warningList.isEmpty()) Tier0Status.PASS else Tier0Status.WARN,
            rejectReason = null,
            warnings = warningList,
            voicedRmsMedianDbfs = voicedRmsMedianDbfs,
            snrDb = snrDb,
        )
    }

    fun buildRejectSummary(
        input: DiagnosisInput,
        reason: Tier0RejectReason,
    ): DiagnosisSummaryDto {
        val ref = input.reference as? DiagnosisReferenceInput.Present
        return DiagnosisSummaryDto(
            schemaVersion = 1,
            takeId = input.takeId,
            songId = ref?.songId,
            createdAtUtc = input.createdAtUtc,
            mode = if (ref != null) SingingMode.KARAOKE else SingingMode.SOLO,
            baselineSource = BaselineSource.FALLBACK,
            tier0Status = Tier0Status.REJECT,
            tier0RejectReason = reason,
            tier0Warnings = emptyList(),
            octaveShift = 0,
            takeStartMediaFrame = ref?.takeStartMediaFrame ?: 0L,
            soloMetrics = SoloMetricsDto(
                voicedDurationMs = input.tier0Input.voicedDurationMs,
                pitchStabilityScore = 0.0,
                dynamicsRangeDb = 0.0,
                snrDb = 0.0,
            ),
            karaokeMetrics = null,
            priorityIssues = emptyList(),
            timbreOptions = emptyList(),
            expressionAdvice = emptyList(),
            suppressedNotes = emptyList(),
        )
    }

    private fun reject(
        reason: Tier0RejectReason,
        voicedRmsMedianDbfs: Float,
    ): Tier0EvaluationResult = Tier0EvaluationResult(
        status = Tier0Status.REJECT,
        rejectReason = reason,
        warnings = emptyList(),
        voicedRmsMedianDbfs = voicedRmsMedianDbfs,
        snrDb = 0.0,
    )
}
