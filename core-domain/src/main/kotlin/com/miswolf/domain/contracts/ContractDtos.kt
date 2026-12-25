@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.miswolf.domain.contracts

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

object ContractJson {
    val strict: Json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = false
        allowSpecialFloatingPointValues = false
        isLenient = false
    }

    val persistentRead: Json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
        allowSpecialFloatingPointValues = false
        isLenient = false
    }
}

@Serializable(with = ParamValueSerializer::class)
sealed interface ParamValue {
    data class Str(val value: String) : ParamValue
    data class Num(val value: Double) : ParamValue {
        init {
            require(value.isFinite()) { "ParamValue.Num must be finite" }
        }
    }
    data class IntVal(val value: Long) : ParamValue
    data class Bool(val value: Boolean) : ParamValue
}

object ParamValueSerializer : KSerializer<ParamValue> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ParamValue")

    override fun serialize(encoder: Encoder, value: ParamValue) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("ParamValue supports JSON encoding only")
        val primitive = when (value) {
            is ParamValue.Str -> JsonPrimitive(value.value)
            is ParamValue.Num -> {
                if (!value.value.isFinite()) {
                    throw SerializationException("Non-finite float in ParamValue.Num")
                }
                JsonPrimitive(value.value)
            }
            is ParamValue.IntVal -> JsonPrimitive(value.value)
            is ParamValue.Bool -> JsonPrimitive(value.value)
        }
        jsonEncoder.encodeJsonElement(primitive)
    }

    override fun deserialize(decoder: Decoder): ParamValue {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("ParamValue supports JSON decoding only")
        val element = jsonDecoder.decodeJsonElement()
        if (element is JsonNull || element !is JsonPrimitive) {
            throw SerializationException("ParamValue must be a non-null JSON primitive")
        }
        if (element.isString) {
            return ParamValue.Str(element.content)
        }
        element.booleanOrNull?.let { return ParamValue.Bool(it) }
        val raw = element.content
        if (!raw.contains('.') && !raw.contains('e') && !raw.contains('E')) {
            element.longOrNull?.let { return ParamValue.IntVal(it) }
        }
        val d = element.doubleOrNull
            ?: throw SerializationException("Unsupported ParamValue primitive: $raw")
        if (!d.isFinite()) {
            throw SerializationException("Non-finite number in ParamValue: $raw")
        }
        return ParamValue.Num(d)
    }
}

@Serializable
enum class SingingMode {
    @SerialName("solo") SOLO,
    @SerialName("karaoke") KARAOKE,
}

@Serializable
enum class Tier0Status {
    @SerialName("pass") PASS,
    @SerialName("warn") WARN,
    @SerialName("reject") REJECT,
}

@Serializable
enum class Tier0RejectReason {
    @SerialName("SYS_NON_FINITE") SYS_NON_FINITE,
    @SerialName("SYS_CLIPPING") SYS_CLIPPING,
    @SerialName("SYS_DISCONTINUITY_REJECT") SYS_DISCONTINUITY_REJECT,
    @SerialName("SYS_INSUFFICIENT_VOICED_DATA") SYS_INSUFFICIENT_VOICED_DATA,
}

@Serializable
enum class Tier0Warning {
    @SerialName("SYS_HIGH_NOISE") SYS_HIGH_NOISE,
    @SerialName("SYS_BT_MIC") SYS_BT_MIC,
    @SerialName("SYS_AGC_SUSPECTED") SYS_AGC_SUSPECTED,
    @SerialName("SYS_HPF_SUSPECTED") SYS_HPF_SUSPECTED,
    @SerialName("SYS_CLIP_WARN") SYS_CLIP_WARN,
    @SerialName("SYS_DISCONTINUITY_WARN") SYS_DISCONTINUITY_WARN,
    @SerialName("SYS_FLOOR_CLAMP_WARN") SYS_FLOOR_CLAMP_WARN,
}

@Serializable
enum class FindingCategory {
    @SerialName("priority") PRIORITY,
    @SerialName("timbre") TIMBRE,
    @SerialName("expression_advice") EXPRESSION_ADVICE,
}

@Serializable
enum class BaselineSource {
    @SerialName("calibrated") CALIBRATED,
    @SerialName("auto_inferred") AUTO_INFERRED,
    @SerialName("fallback") FALLBACK,
}

@Serializable
enum class ModelLicense {
    @SerialName("MIT") MIT,
    @SerialName("Apache-2.0") APACHE_2_0,
}

@Serializable
data class SoloMetricsDto(
    @SerialName("voiced_duration_ms") val voicedDurationMs: Long,
    @SerialName("pitch_stability_score") val pitchStabilityScore: Double,
    @SerialName("dynamics_range_db") val dynamicsRangeDb: Double,
    @SerialName("snr_db") val snrDb: Double,
)

@Serializable
data class KaraokeMetricsDto(
    @SerialName("pitch_match_pct") val pitchMatchPct: Double,
    @SerialName("rhythm_error_mean_ms") val rhythmErrorMeanMs: Double,
    @SerialName("rhythm_abs_error_mean_ms") val rhythmAbsErrorMeanMs: Double,
    @SerialName("rhythm_error_sd_ms") val rhythmErrorSdMs: Double,
    @SerialName("rhythm_lag_saturated") val rhythmLagSaturated: Boolean,
)

@Serializable
data class FindingDto(
    @SerialName("rule_id") val ruleId: String,
    @SerialName("category") val category: FindingCategory,
    @SerialName("tier") val tier: Int,
    @SerialName("priority") val priority: Int,
    @SerialName("is_vocal_safety_load") val isVocalSafetyLoad: Boolean,
    @SerialName("message_key") val messageKey: String,
    @SerialName("params") val params: Map<String, ParamValue>,
    @SerialName("start_ms") val startMs: Long,
    @SerialName("end_ms") val endMs: Long,
    @SerialName("is_song_wide") val isSongWide: Boolean,
)

@Serializable
data class SourceSpanDto(
    @SerialName("start_ms") val startMs: Long,
    @SerialName("end_ms") val endMs: Long,
    @SerialName("is_song_wide") val isSongWide: Boolean,
)

@Serializable
data class ExpressionAdviceDto(
    @SerialName("rule_id") val ruleId: String,
    @SerialName("category") val category: FindingCategory,
    @SerialName("tier") val tier: Int,
    @SerialName("priority") val priority: Int,
    @SerialName("is_vocal_safety_load") val isVocalSafetyLoad: Boolean,
    @SerialName("message_key") val messageKey: String,
    @SerialName("params") val params: Map<String, ParamValue>,
    @SerialName("source_span") val sourceSpan: SourceSpanDto,
)

@Serializable
data class SuppressedNoteDto(
    @SerialName("rule_id") val ruleId: String,
    @SerialName("message_key") val messageKey: String,
    @SerialName("params") val params: Map<String, ParamValue>,
)

@Serializable
data class DiagnosisSummaryDto(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("take_id") val takeId: String,
    @SerialName("song_id") val songId: String? = null,
    @SerialName("created_at_utc") val createdAtUtc: String,
    @SerialName("mode") val mode: SingingMode,
    @SerialName("baseline_source") val baselineSource: BaselineSource,
    @SerialName("tier0_status") val tier0Status: Tier0Status,
    @SerialName("tier0_reject_reason") val tier0RejectReason: Tier0RejectReason? = null,
    @SerialName("tier0_warnings") val tier0Warnings: List<Tier0Warning> = emptyList(),
    @SerialName("octave_shift") val octaveShift: Int = 0,
    @SerialName("take_start_media_frame") val takeStartMediaFrame: Long = 0L,
    @SerialName("solo_metrics") val soloMetrics: SoloMetricsDto,
    @SerialName("karaoke_metrics") val karaokeMetrics: KaraokeMetricsDto? = null,
    @SerialName("priority_issues") val priorityIssues: List<FindingDto> = emptyList(),
    @SerialName("timbre_options") val timbreOptions: List<FindingDto> = emptyList(),
    @SerialName("expression_advice") val expressionAdvice: List<ExpressionAdviceDto> = emptyList(),
    @SerialName("suppressed_notes") val suppressedNotes: List<SuppressedNoteDto> = emptyList(),
)

@Serializable
data class VoiceBaselineDto(
    @SerialName("f0_median_midi") val f0MedianMidi: Float,
    @SerialName("f0_p10_midi") val f0P10Midi: Float,
    @SerialName("f0_p90_midi") val f0P90Midi: Float,
    @SerialName("hnr_median_db") val hnrMedianDb: Float,
    @SerialName("cpp_median_db") val cppMedianDb: Float,
    @SerialName("h1_h2_median_db") val h1H2MedianDb: Float? = null,
    @SerialName("rms_median_dbfs") val rmsMedianDbfs: Float,
    @SerialName("voiced_duration_ms") val voicedDurationMs: Long,
)

@Serializable
data class CalibrationProfileDto(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("route_fingerprint") val routeFingerprint: String,
    @SerialName("calibrated_at_utc") val calibratedAtUtc: String,
    @SerialName("noise_floor_dbfs") val noiseFloorDbfs: Float,
    @SerialName("floor_clamp_ratio") val floorClampRatio: Float,
    @SerialName("latency_offset_samples") val latencyOffsetSamples: Long,
    @SerialName("chest_baseline") val chestBaseline: VoiceBaselineDto? = null,
    @SerialName("falsetto_baseline") val falsettoBaseline: VoiceBaselineDto? = null,
)

@Serializable
data class ModelManifestDto(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("model_id") val modelId: String,
    @SerialName("source_type") val sourceType: Int,
    @SerialName("license") val license: ModelLicense,
    @SerialName("sample_rate") val sampleRate: Int,
    @SerialName("chunk_samples") val chunkSamples: Int,
    @SerialName("overlap_samples") val overlapSamples: Int,
    @SerialName("min_ram_gb") val minRamGb: Int,
    @SerialName("sha256") val sha256: String,
    @SerialName("nuance_pitch_conf_threshold") val nuancePitchConfThreshold: Float = 0.75f,
)

@Serializable
data class SongMetaDto(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("song_id") val songId: String,
    @SerialName("source_type") val sourceType: Int,
    @SerialName("model_id") val modelId: String,
    @SerialName("total_samples_48k") val totalSamples48k: Long,
    @SerialName("duration_ms") val durationMs: Long,
    @SerialName("input_sha256") val inputSha256: String,
)

@Serializable
data class SeparationCheckpointDto(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("job_id") val jobId: String,
    @SerialName("stage") val stage: String,
    @SerialName("song_id") val songId: String? = null,
    @SerialName("model_id") val modelId: String,
    @SerialName("model_sha256") val modelSha256: String,
    @SerialName("source_type") val sourceType: Int,
    @SerialName("input_sha256") val inputSha256: String,
    @SerialName("total_frames_44k") val totalFrames44k: Long,
    @SerialName("chunk_samples") val chunkSamples: Int,
    @SerialName("overlap_samples") val overlapSamples: Int,
    @SerialName("completed_chunks") val completedChunks: Int,
    @SerialName("total_chunks") val totalChunks: Int,
    @SerialName("written_frames_44k") val writtenFrames44k: Long,
    @SerialName("vocals_tail_file") val vocalsTailFile: String,
    @SerialName("no_vocals_tail_file") val noVocalsTailFile: String? = null,
)

@Serializable
@JsonClassDiscriminator("kind")
sealed interface ReferenceData {
    @Serializable
    @SerialName("absent")
    data object Absent : ReferenceData

    @Serializable
    @SerialName("present")
    data class Present(
        @SerialName("song_id") val songId: String,
        @SerialName("take_start_media_frame") val takeStartMediaFrame: Long = 0L,
    ) : ReferenceData
}
