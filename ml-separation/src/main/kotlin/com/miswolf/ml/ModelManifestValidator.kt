package com.miswolf.ml

import com.miswolf.domain.contracts.ModelManifestDto

interface DeviceMemoryProvider {
    val totalRamBytes: Long
    val availRamBytes: Long
    val isLowMemory: Boolean
}

sealed interface ManifestValidationResult {
    data object Valid : ManifestValidationResult
    data class Invalid(val reason: String) : ManifestValidationResult
}

object ModelManifestValidator {
    private val MODEL_ID_REGEX = Regex("^[a-z0-9_]+$")
    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    private const val UMXHQ_MIN_TOTAL_RAM = 3_500_000_000L
    private const val UMXHQ_MIN_AVAIL_RAM = 512L * 1024L * 1024L
    private const val HTDEMUCS_MIN_TOTAL_RAM = 5_500_000_000L
    private const val HTDEMUCS_MIN_AVAIL_RAM = 1_400L * 1024L * 1024L

    fun validate(
        manifest: ModelManifestDto,
        memory: DeviceMemoryProvider? = null,
    ): ManifestValidationResult {
        if (manifest.schemaVersion != 1) {
            return ManifestValidationResult.Invalid("Unsupported schema_version: ${manifest.schemaVersion}")
        }
        if (!MODEL_ID_REGEX.matches(manifest.modelId)) {
            return ManifestValidationResult.Invalid("Invalid model_id: ${manifest.modelId}")
        }
        if (manifest.sourceType !in 1..2) {
            return ManifestValidationResult.Invalid("Unsupported source_type: ${manifest.sourceType}")
        }
        if (!SHA256_REGEX.matches(manifest.sha256)) {
            return ManifestValidationResult.Invalid("Invalid sha256 format")
        }
        if (manifest.sampleRate != 44100) {
            return ManifestValidationResult.Invalid("Unsupported sample_rate: ${manifest.sampleRate}")
        }
        if (manifest.chunkSamples <= 0 || manifest.overlapSamples <= 0 ||
            manifest.overlapSamples > manifest.chunkSamples / 2
        ) {
            return ManifestValidationResult.Invalid("Invalid chunk/overlap samples")
        }
        if (manifest.minRamGb <= 0) {
            return ManifestValidationResult.Invalid("min_ram_gb must be positive")
        }
        if (!manifest.nuancePitchConfThreshold.isFinite() ||
            manifest.nuancePitchConfThreshold < 0.5f ||
            manifest.nuancePitchConfThreshold > 1.0f
        ) {
            return ManifestValidationResult.Invalid("Invalid nuance_pitch_conf_threshold")
        }
        if (memory != null) {
            val (minTotal, minAvail) = if (manifest.sourceType == 2) {
                HTDEMUCS_MIN_TOTAL_RAM to HTDEMUCS_MIN_AVAIL_RAM
            } else {
                UMXHQ_MIN_TOTAL_RAM to UMXHQ_MIN_AVAIL_RAM
            }
            if (memory.isLowMemory || memory.totalRamBytes < minTotal || memory.availRamBytes < minAvail) {
                return ManifestValidationResult.Invalid("Insufficient device RAM for ${manifest.modelId}")
            }
        }
        return ManifestValidationResult.Valid
    }
}
