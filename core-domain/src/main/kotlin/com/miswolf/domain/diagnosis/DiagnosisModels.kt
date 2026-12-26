package com.miswolf.domain.diagnosis

import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.CalibrationProfileDto
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.KaraokeMetricsDto
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SoloMetricsDto
import com.miswolf.domain.contracts.SourceSpanDto
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.floor
import kotlin.math.roundToInt

object MwChannel {
    const val F0_MIDI = 0
    const val PITCH_CONF = 1
    const val VOICED_MASK = 2
    const val RMS_DBFS = 3
    const val HNR_DB = 4
    const val CPP_DB = 5
    const val SPECTRAL_FLUX = 6
    const val SINGER_CORE_DB = 7
    const val CENTROID_HZ = 8
    const val H1_H2_DB = 9
    const val JITTER_PCT = 10
    const val SHIMMER_PCT = 11
    const val NUM_CHANNELS = 12
}

object MwNoteFlags {
    const val HIGH_CONF_NUANCE_ELIGIBLE = 0x01
}

data class Tier0GuardInput(
    val recordedSamples: Long,
    val discontinuitySamples: Long,
    val nonFiniteCount: Long,
    val voicedDurationMs: Long,
    val rawClipRatio: Float,
    val clipRatioVoiced: Float,
    val agcSuspected: Boolean,
    val hpfSuspected: Boolean,
    val noiseFloorDbfs: Float,
    val floorClampRatio: Float,
    val isBtMic: Boolean,
)

sealed interface DiagnosisReferenceInput {
    data object Absent : DiagnosisReferenceInput

    data class Present(
        val songId: String,
        val features: ExtractedFeaturesDto,
        val takeStartMediaFrame: Long = 0L,
    ) : DiagnosisReferenceInput
}

data class DiagnosisInput(
    val takeId: String,
    val createdAtUtc: String,
    val userFeatures: ExtractedFeaturesDto,
    val tier0Input: Tier0GuardInput,
    val reference: DiagnosisReferenceInput = DiagnosisReferenceInput.Absent,
    val calibration: CalibrationProfileDto? = null,
)

enum class RuleScope {
    PHRASE,
    SONG_WIDE,
}

enum class BaselineRequirement {
    NONE,
    OPTIONAL_DEMOTE,
    REQUIRED_OR_STRICT_SAFETY,
}

data class Tier0EvaluationResult(
    val status: Tier0Status,
    val rejectReason: Tier0RejectReason?,
    val warnings: List<Tier0Warning>,
    val voicedRmsMedianDbfs: Float,
    val snrDb: Double,
)

data class CrossTrackAlignmentResult(
    val octaveShift: Int,
    val takeStartFrame: Int,
    val alignedLen: Int,
    val globalRhythmLagMs: Double,
    val rhythmErrorMeanMs: Double,
    val rhythmAbsErrorMeanMs: Double,
    val rhythmErrorSdMs: Double,
    val rhythmLagSaturated: Boolean,
    val validRhythmPhrases: Int,
)

data class ResolvedBaseline(
    val source: BaselineSource,
    val chestHnrMedianDb: Double?,
    val chestCppMedianDb: Double?,
    val chestRmsMedianDbfs: Double?,
    val falsettoHnrMedianDb: Double?,
    val falsettoCppMedianDb: Double?,
    val falsettoRmsMedianDbfs: Double?,
    val falsettoRegisterThresholdMidi: Double?,
    val midCoreMedianDb: Double?,
    val midCentroidMedianHz: Double?,
    val midHnrMedianDb: Double?,
    val midRmsMedianDbfs: Double?,
)

data class PhraseStats(
    val phraseIndex: Int,
    val startFrame: Int,
    val endFrame: Int,
    val startMs: Long,
    val endMs: Long,
    val voicedFrames: Int,
    val f0MedianMidi: Double,
    val rmsMedianDbfs: Double,
    val hnrMedianDb: Double,
    val cppMedianDb: Double,
    val coreMedianDb: Double,
    val centroidMedianHz: Double,
    val jitterMaxPct: Double,
    val shimmerMaxPct: Double,
    val hasJitterShimmerValid: Boolean,
    val madCent: Double,
    val hasDropout: Boolean,
    val isHighRegister: Boolean,
    val isFalsettoRegister: Boolean,
    val isUnCalibratedHigh85: Boolean,
    val pitchErrorMedianCent: Double?,
    val landingErrorAbsCent: Double?,
    val tailDeltaCent: Double?,
    val tailFrames: Int,
    val refTailDeltaCent: Double?,
    val refRmsDeltaFromMidDb: Double?,
)

data class DiagnosisContext(
    val input: DiagnosisInput,
    val mode: SingingMode,
    val tier0: Tier0EvaluationResult,
    val warningSet: Set<Tier0Warning>,
    val alignment: CrossTrackAlignmentResult?,
    val baseline: ResolvedBaseline,
    val highRegisterThresholdMidi: Double,
    val userF0P85Midi: Double,
    val totalDurationMs: Long,
    val alignedPhrases: List<PhraseBoundary>,
    val phraseStats: List<PhraseStats>,
    val soloMetrics: SoloMetricsDto,
    val karaokeMetrics: KaraokeMetricsDto?,
    val voicedPrefixSum: IntArray,
    val userCenterF0Aligned: FloatArray,
    val scratch: PhraseStatsScratch,
)

data class RuleFinding(
    val ruleId: String,
    val category: FindingCategory,
    val tier: Int,
    val priority: Int,
    val isVocalSafetyLoad: Boolean,
    val messageKey: String,
    val params: Map<String, ParamValue>,
    val startMs: Long,
    val endMs: Long,
    val isSongWide: Boolean,
    val severityScore: Double,
    val phraseIndex: Int = -1,
    val eligiblePhrases: Int = 0,
    val sourceSpan: SourceSpanDto? = null,
)

interface DiagnosisRule {
    val ruleId: String
    val category: FindingCategory
    val tier: Int
    val priority: Int
    val scope: RuleScope
    val requiresRef: Boolean
    val isVocalSafetyLoad: Boolean
    val baselineRequirement: BaselineRequirement
    val suppressedByWarnings: Set<Tier0Warning>

    fun evaluate(ctx: DiagnosisContext): List<RuleFinding>
}

object DiagnosisFormatting {
    private val NOTE_NAMES = arrayOf(
        "C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"
    )

    fun midiToNoteName(midi: Double): String {
        if (!midi.isFinite()) return "C-1"
        val rounded = midi.roundToInt().coerceIn(0, 127)
        val pitchClass = ((rounded % 12) + 12) % 12
        val octave = floor(rounded / 12.0).toInt() - 1
        return "${NOTE_NAMES[pitchClass]}$octave"
    }

    fun round1(value: Double): Double {
        if (!value.isFinite()) return 0.0
        val scaled = BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).toDouble()
        return if (scaled == 0.0) 0.0 else scaled
    }

    fun round2(value: Double): Double {
        if (!value.isFinite()) return 0.0
        val scaled = BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toDouble()
        return if (scaled == 0.0) 0.0 else scaled
    }
}
