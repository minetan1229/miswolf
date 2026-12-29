package com.miswolf.app.storage

import com.miswolf.app.diagnostics.DiagnosticRingLogger
import com.miswolf.domain.contracts.CalibrationProfileDto
import com.miswolf.domain.contracts.VoiceBaselineDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import kotlin.math.roundToLong

/**
 * Per-audio-route calibration profile persisted in milliseconds so it stays valid
 * across sample rate conversions and survives process restarts.
 */
data class CalibrationProfile(
    val routeKey: String,
    val inputDeviceType: Int,
    val outputDeviceType: Int,
    val sampleRateHz: Int,
    val noiseFloorDbfs: Float,
    val latencyOffsetMs: Double,
    val floorClampRatio: Float,
    val updatedAtUtcMs: Long,
    val chestBaseline: VoiceBaselineDto? = null,
    val falsettoBaseline: VoiceBaselineDto? = null,
) {
    fun latencyOffsetSamples(targetSampleRateHz: Int = sampleRateHz): Long {
        val sr = targetSampleRateHz.coerceIn(8_000, 192_000)
        val clampedMs = if (latencyOffsetMs.isFinite()) latencyOffsetMs.coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS) else 0.0
        val maxSamples = ((MAX_LATENCY_MS * sr) / 1000.0).roundToLong()
        return ((clampedMs * sr) / 1000.0).roundToLong()
            .coerceIn(-maxSamples, maxSamples)
    }

    fun toDto(engineSampleRateHz: Int = 48_000): CalibrationProfileDto = CalibrationProfileDto(
        schemaVersion = 1,
        routeFingerprint = routeKey,
        calibratedAtUtc = Instant.ofEpochMilli(updatedAtUtcMs.coerceIn(0L, MAX_EPOCH_MS)).toString(),
        noiseFloorDbfs = noiseFloorDbfs,
        floorClampRatio = floorClampRatio,
        latencyOffsetSamples = latencyOffsetSamples(engineSampleRateHz),
        chestBaseline = chestBaseline,
        falsettoBaseline = falsettoBaseline,
    )

    companion object {
        const val MIN_LATENCY_MS: Double = -1000.0
        const val MAX_LATENCY_MS: Double = 1000.0
        const val MIN_NOISE_FLOOR_DBFS: Float = -120.0f
        const val MAX_NOISE_FLOOR_DBFS: Float = -10.0f
        const val MAX_EPOCH_MS: Long = 253_402_300_799_999L

        fun compositeKey(inputDeviceType: Int, outputDeviceType: Int, sampleRateHz: Int): String =
            "$inputDeviceType:$outputDeviceType:$sampleRateHz"

        fun samplesToClampedMs(samples: Long, sampleRateHz: Int): Double {
            val sr = sampleRateHz.coerceIn(8_000, 192_000)
            val rawMs = (samples.toDouble() * 1000.0) / sr.toDouble()
            return if (rawMs.isFinite()) rawMs.coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS) else 0.0
        }
    }
}

interface CalibrationProfileStore {
    fun load(routeKey: String): CalibrationProfile?
    fun loadAll(): Map<String, CalibrationProfile>
    fun save(profile: CalibrationProfile)
}

/**
 * JSON file-backed [CalibrationProfileStore] using atomic writes and strict bounds clamping.
 */
class JsonFileCalibrationProfileStore(
    private val file: File,
    private val logger: DiagnosticRingLogger = DiagnosticRingLogger.shared,
) : CalibrationProfileStore {
    private val lock = Any()
    private var cachedProfiles: Map<String, CalibrationProfile>? = null

    override fun load(routeKey: String): CalibrationProfile? = synchronized(lock) {
        loadAllLocked()[routeKey]
    }

    override fun loadAll(): Map<String, CalibrationProfile> = synchronized(lock) {
        loadAllLocked()
    }

    override fun save(profile: CalibrationProfile) = synchronized(lock) {
        val sanitized = sanitize(profile)
        val current = LinkedHashMap(loadAllLocked())
        current[sanitized.routeKey] = sanitized
        // Retain newest profiles by updatedAtUtcMs while always preserving the just-saved profile.
        val trimmed = if (current.size > MAX_PROFILES) {
            val others = current.values
                .filter { it.routeKey != sanitized.routeKey }
                .sortedWith(compareByDescending<CalibrationProfile> { it.updatedAtUtcMs }.thenBy { it.routeKey })
                .take(MAX_PROFILES - 1)
            (listOf(sanitized) + others).associateBy { it.routeKey }
        } else {
            current
        }
        val payload = buildJsonObject {
            put("schema_version", SCHEMA_VERSION)
            put(
                "profiles",
                buildJsonObject {
                    for ((key, p) in trimmed) {
                        put(
                            key,
                            buildJsonObject {
                                put("input_device_type", p.inputDeviceType)
                                put("output_device_type", p.outputDeviceType)
                                put("sample_rate_hz", p.sampleRateHz)
                                put("noise_floor_dbfs", p.noiseFloorDbfs.toDouble())
                                put("latency_offset_ms", p.latencyOffsetMs)
                                put("floor_clamp_ratio", p.floorClampRatio.toDouble())
                                put("updated_at_utc_ms", p.updatedAtUtcMs)
                                p.chestBaseline?.let { put("chest_baseline", encodeBaseline(it)) }
                                p.falsettoBaseline?.let { put("falsetto_baseline", encodeBaseline(it)) }
                            },
                        )
                    }
                },
            )
        }
        val bytes = json.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8)
        MiswolfStorageLayout.atomicWriteBytes(file, bytes)
        cachedProfiles = trimmed
    }

    private fun loadAllLocked(): Map<String, CalibrationProfile> {
        cachedProfiles?.let { return it }
        if (!file.exists() || !file.isFile) {
            cachedProfiles = emptyMap()
            return emptyMap()
        }
        val loaded = try {
            val content = file.readText(Charsets.UTF_8)
            val root = json.parseToJsonElement(content).jsonObject
            val version = root["schema_version"]?.jsonPrimitive?.int ?: 0
            if (version != SCHEMA_VERSION) {
                logger.warn(TAG, "Unsupported calibration_profiles schema_version=$version; quarantining")
                quarantineCorruptFile()
                emptyMap()
            } else {
                val profilesObj = root["profiles"]?.jsonObject ?: return emptyMap()
                val out = LinkedHashMap<String, CalibrationProfile>(profilesObj.size)
                for ((key, elem) in profilesObj) {
                    runCatching {
                        val obj = elem.jsonObject
                        val inputType = obj.getValue("input_device_type").jsonPrimitive.int
                        val outputType = obj.getValue("output_device_type").jsonPrimitive.int
                        val sr = obj.getValue("sample_rate_hz").jsonPrimitive.int
                        require(sr in 8_000..192_000) { "Out-of-range sample_rate_hz=$sr" }
                        val noise = obj.getValue("noise_floor_dbfs").jsonPrimitive.float
                        val latencyMs = obj.getValue("latency_offset_ms").jsonPrimitive.double
                        val clampRatio = obj.getValue("floor_clamp_ratio").jsonPrimitive.float
                        val updatedAt = obj.getValue("updated_at_utc_ms").jsonPrimitive.long
                        val chest = obj["chest_baseline"]?.let { runCatching { decodeBaseline(it.jsonObject) }.getOrNull() }
                        val falsetto = obj["falsetto_baseline"]?.let { runCatching { decodeBaseline(it.jsonObject) }.getOrNull() }
                        val profile = sanitize(
                            CalibrationProfile(
                                routeKey = key,
                                inputDeviceType = inputType,
                                outputDeviceType = outputType,
                                sampleRateHz = sr,
                                noiseFloorDbfs = noise,
                                latencyOffsetMs = latencyMs,
                                floorClampRatio = clampRatio,
                                updatedAtUtcMs = updatedAt,
                                chestBaseline = chest,
                                falsettoBaseline = falsetto,
                            ),
                        )
                        out[profile.routeKey] = profile
                    }.onFailure { err ->
                        logger.warn(TAG, "Skipping corrupt calibration entry '$key': ${err.message}")
                    }
                }
                out
            }
        } catch (e: Exception) {
            logger.warn(TAG, "Corrupt calibration profile store at ${file.name}: ${e.message}")
            quarantineCorruptFile()
            emptyMap()
        }
        cachedProfiles = loaded
        return loaded
    }

    private fun quarantineCorruptFile() {
        runCatching {
            val corruptCopy = File(file.parentFile, "${file.name}.corrupt")
            if (corruptCopy.exists()) corruptCopy.delete()
            if (!file.renameTo(corruptCopy)) {
                logger.warn(TAG, "Could not rename corrupt calibration file ${file.name}")
            }
        }
    }

    private fun sanitize(profile: CalibrationProfile): CalibrationProfile {
        val sr = profile.sampleRateHz.coerceIn(8_000, 192_000)
        val noise = if (profile.noiseFloorDbfs.isFinite()) {
            profile.noiseFloorDbfs.coerceIn(
                CalibrationProfile.MIN_NOISE_FLOOR_DBFS,
                CalibrationProfile.MAX_NOISE_FLOOR_DBFS,
            )
        } else {
            -75.0f
        }
        val latencyMs = if (profile.latencyOffsetMs.isFinite()) {
            profile.latencyOffsetMs.coerceIn(
                CalibrationProfile.MIN_LATENCY_MS,
                CalibrationProfile.MAX_LATENCY_MS,
            )
        } else {
            0.0
        }
        val clampRatio = if (profile.floorClampRatio.isFinite()) {
            profile.floorClampRatio.coerceIn(0.0f, 1.0f)
        } else {
            0.0f
        }
        val expectedKey = CalibrationProfile.compositeKey(
            profile.inputDeviceType,
            profile.outputDeviceType,
            sr,
        )
        return profile.copy(
            routeKey = expectedKey,
            sampleRateHz = sr,
            noiseFloorDbfs = noise,
            latencyOffsetMs = latencyMs,
            floorClampRatio = clampRatio,
            updatedAtUtcMs = profile.updatedAtUtcMs.coerceIn(0L, CalibrationProfile.MAX_EPOCH_MS),
            chestBaseline = sanitizeBaseline(profile.chestBaseline),
            falsettoBaseline = sanitizeBaseline(profile.falsettoBaseline),
        )
    }

    private fun sanitizeBaseline(baseline: VoiceBaselineDto?): VoiceBaselineDto? {
        if (baseline == null) return null
        val finiteCore = baseline.f0MedianMidi.isFinite() &&
            baseline.f0P10Midi.isFinite() &&
            baseline.f0P90Midi.isFinite() &&
            baseline.hnrMedianDb.isFinite() &&
            baseline.cppMedianDb.isFinite() &&
            baseline.rmsMedianDbfs.isFinite()
        if (!finiteCore || baseline.voicedDurationMs < 0L) return null
        val safeH1H2 = baseline.h1H2MedianDb?.takeIf { it.isFinite() }
        return baseline.copy(h1H2MedianDb = safeH1H2)
    }

    private fun encodeBaseline(b: VoiceBaselineDto): JsonObject = buildJsonObject {
        put("f0_median_midi", b.f0MedianMidi.toDouble())
        put("f0_p10_midi", b.f0P10Midi.toDouble())
        put("f0_p90_midi", b.f0P90Midi.toDouble())
        put("hnr_median_db", b.hnrMedianDb.toDouble())
        put("cpp_median_db", b.cppMedianDb.toDouble())
        b.h1H2MedianDb?.takeIf { it.isFinite() }?.let { put("h1_h2_median_db", it.toDouble()) }
        put("rms_median_dbfs", b.rmsMedianDbfs.toDouble())
        put("voiced_duration_ms", b.voicedDurationMs)
    }

    private fun decodeBaseline(obj: JsonObject): VoiceBaselineDto = VoiceBaselineDto(
        f0MedianMidi = obj.getValue("f0_median_midi").jsonPrimitive.float,
        f0P10Midi = obj.getValue("f0_p10_midi").jsonPrimitive.float,
        f0P90Midi = obj.getValue("f0_p90_midi").jsonPrimitive.float,
        hnrMedianDb = obj.getValue("hnr_median_db").jsonPrimitive.float,
        cppMedianDb = obj.getValue("cpp_median_db").jsonPrimitive.float,
        h1H2MedianDb = obj["h1_h2_median_db"]?.jsonPrimitive?.floatOrNull,
        rmsMedianDbfs = obj.getValue("rms_median_dbfs").jsonPrimitive.float,
        voicedDurationMs = obj.getValue("voiced_duration_ms").jsonPrimitive.long,
    )

    companion object {
        private const val TAG = "CalibrationProfileStore"
        const val SCHEMA_VERSION: Int = 1
        private const val MAX_PROFILES: Int = 32

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = false
        }
    }
}
