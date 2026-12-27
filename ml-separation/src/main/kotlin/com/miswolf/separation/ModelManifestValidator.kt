package com.miswolf.separation

import com.miswolf.domain.contracts.ContractJson
import com.miswolf.domain.contracts.ModelLicense
import com.miswolf.domain.contracts.ModelManifestDto
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

object SeparationStatus {
    const val OK = 0
    const val ERR_INVALID_ARG = -101
    const val ERR_CANCELLED = -105
    const val ERR_FORMAT_CORRUPT = -304
    const val ERR_IO = -401
    const val ERR_OUT_OF_MEMORY = -402
    const val ERR_INTERNAL = -500
}

data class DeviceMemoryInfo(
    val totalRamBytes: Long,
    val availRamBytes: Long,
    val isLowMemory: Boolean,
)

fun interface DeviceMemoryProvider {
    fun query(): DeviceMemoryInfo
}

data class TensorSpec(
    val name: String,
    val shape: LongArray,
    val isFloat32: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TensorSpec) return false
        return name == other.name &&
            shape.contentEquals(other.shape) &&
            isFloat32 == other.isFloat32
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + shape.contentHashCode()
        result = 31 * result + isFloat32.hashCode()
        return result
    }
}

sealed interface ModelValidationResult {
    data object Valid : ModelValidationResult
    data class Invalid(val statusCode: Int, val reason: String) : ModelValidationResult
}

object ModelManifestValidator {
    // Use \A and \z to prevent JVM Pattern '$' matching before a trailing newline.
    private val MODEL_ID_REGEX = Regex("\\A[a-z0-9_]+\\z")
    private val SHA256_REGEX = Regex("\\A[0-9a-f]{64}\\z")
    internal const val PLACEHOLDER_SHA256 =
        "0000000000000000000000000000000000000000000000000000000000000000"

    private const val EXPECTED_SAMPLE_RATE = 44_100
    private const val EXPECTED_CHANNELS = 2L
    private const val EXPECTED_BATCH = 1L
    private const val MIN_CONF_THRESHOLD = 0.5f
    private const val MAX_CONF_THRESHOLD = 1.0f

    // 60s at 44.1kHz; guarantees chunkSamples * 2 and overlapSamples * 8 never overflow Int.
    const val MAX_CHUNK_SAMPLES = 44_100 * 60

    private const val UMXHQ_MIN_TOTAL_RAM_BYTES = 3_500_000_000L
    private const val UMXHQ_MIN_AVAIL_RAM_BYTES = 512L * 1024L * 1024L
    private const val HTDEMUCS_MIN_TOTAL_RAM_BYTES = 5_500_000_000L
    private const val HTDEMUCS_MIN_AVAIL_RAM_BYTES = 1_400L * 1024L * 1024L
    private const val REAL_DEVICE_RAM_MARGIN_BYTES = 500_000_000L

    private val SUPPORTED_SOURCE_TYPES = setOf(1, 2)
    private val SUPPORTED_LICENSES = setOf(ModelLicense.MIT, ModelLicense.APACHE_2_0)
    private val LICENSE_WIRE_NAMES = mapOf(
        ModelLicense.MIT to "MIT",
        ModelLicense.APACHE_2_0 to "Apache-2.0",
    )
    private val SINGLE_STEM_OUTPUT_NAMES = setOf("vocals")
    private val TWO_STEM_OUTPUT_NAMES = setOf("vocals", "no_vocals")

    fun validateManifest(manifest: ModelManifestDto): ModelValidationResult {
        if (manifest.schemaVersion != 1) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Unsupported schema_version: ${manifest.schemaVersion}",
            )
        }
        if (!MODEL_ID_REGEX.matches(manifest.modelId)) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "Invalid model_id: ${manifest.modelId}",
            )
        }
        if (manifest.sourceType !in SUPPORTED_SOURCE_TYPES) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "Unsupported source_type: ${manifest.sourceType}",
            )
        }
        if (manifest.license !in SUPPORTED_LICENSES) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "Unsupported license: ${manifest.license}",
            )
        }
        if (!SHA256_REGEX.matches(manifest.sha256) || manifest.sha256 == PLACEHOLDER_SHA256) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Invalid or uninitialized sha256",
            )
        }
        if (manifest.sampleRate != EXPECTED_SAMPLE_RATE) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "Unsupported sample_rate: ${manifest.sampleRate}",
            )
        }
        if (manifest.chunkSamples <= 0 || manifest.chunkSamples > MAX_CHUNK_SAMPLES) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "chunk_samples must be in [1, $MAX_CHUNK_SAMPLES]: ${manifest.chunkSamples}",
            )
        }
        if (manifest.overlapSamples <= 0 || manifest.overlapSamples > manifest.chunkSamples / 2) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "overlap_samples must be in (0, chunk_samples / 2]: ${manifest.overlapSamples}",
            )
        }
        if (manifest.minRamGb <= 0) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "min_ram_gb must be positive: ${manifest.minRamGb}",
            )
        }
        if (!manifest.nuancePitchConfThreshold.isFinite() ||
            manifest.nuancePitchConfThreshold !in MIN_CONF_THRESHOLD..MAX_CONF_THRESHOLD
        ) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "nuance_pitch_conf_threshold must be finite and in [0.5, 1.0]: ${manifest.nuancePitchConfThreshold}",
            )
        }
        return ModelValidationResult.Valid
    }

    /**
     * Strictly parses a raw JSON manifest string (rejecting unknown fields and non-finite
     * NaN/Infinity literals via [ContractJson.strict]) and validates all manifest fields.
     */
    private const val MAX_MANIFEST_JSON_CHARS = 64 * 1024

    fun parseAndValidateManifestJson(rawJson: String): Pair<ModelManifestDto?, ModelValidationResult> {
        if (rawJson.length > MAX_MANIFEST_JSON_CHARS) {
            return null to ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Manifest JSON exceeds maximum allowed size ($MAX_MANIFEST_JSON_CHARS chars)",
            )
        }
        val manifest = try {
            ContractJson.strict.decodeFromString<ModelManifestDto>(rawJson)
        } catch (e: SerializationException) {
            return null to ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Invalid manifest JSON: ${e.message}",
            )
        } catch (e: IllegalArgumentException) {
            return null to ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Invalid manifest JSON: ${e.message}",
            )
        }
        val result = validateManifest(manifest)
        return if (result is ModelValidationResult.Valid) {
            manifest to result
        } else {
            null to result
        }
    }

    fun validateLicenseString(rawLicense: String): Boolean {
        return rawLicense in LICENSE_WIRE_NAMES.values
    }

    fun validateRamGate(
        manifest: ModelManifestDto,
        mem: DeviceMemoryInfo,
    ): ModelValidationResult {
        if (mem.isLowMemory) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_OUT_OF_MEMORY,
                "Device is currently in low-memory state",
            )
        }
        val (sourceMinTotalBytes, minAvailBytes) = when (manifest.sourceType) {
            1 -> UMXHQ_MIN_TOTAL_RAM_BYTES to UMXHQ_MIN_AVAIL_RAM_BYTES
            2 -> HTDEMUCS_MIN_TOTAL_RAM_BYTES to HTDEMUCS_MIN_AVAIL_RAM_BYTES
            else -> return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "Unsupported source_type for RAM gate: ${manifest.sourceType}",
            )
        }
        val manifestMinTotalBytes =
            (manifest.minRamGb.toLong() * 1_000_000_000L - REAL_DEVICE_RAM_MARGIN_BYTES).coerceAtLeast(0L)
        val minTotalBytes = maxOf(sourceMinTotalBytes, manifestMinTotalBytes)

        if (mem.totalRamBytes < minTotalBytes) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_OUT_OF_MEMORY,
                "Total RAM ${mem.totalRamBytes} bytes is below required $minTotalBytes bytes for ${manifest.modelId}",
            )
        }
        if (mem.availRamBytes < minAvailBytes) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_OUT_OF_MEMORY,
                "Available RAM ${mem.availRamBytes} bytes is below required $minAvailBytes bytes for ${manifest.modelId}",
            )
        }
        return ModelValidationResult.Valid
    }

    fun validateSessionMetadata(
        manifest: ModelManifestDto,
        inputs: List<TensorSpec>,
        outputs: List<TensorSpec>,
    ): ModelValidationResult {
        val manifestResult = validateManifest(manifest)
        if (manifestResult is ModelValidationResult.Invalid) {
            return manifestResult
        }
        if (inputs.size != 1) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Model session must expose exactly 1 input tensor, found ${inputs.size}",
            )
        }
        val (requiredOutputs, expectedOutputNames) = when (manifest.sourceType) {
            1 -> 1 to SINGLE_STEM_OUTPUT_NAMES
            2 -> 2 to TWO_STEM_OUTPUT_NAMES
            else -> return ModelValidationResult.Invalid(
                SeparationStatus.ERR_INVALID_ARG,
                "Unsupported source_type: ${manifest.sourceType}",
            )
        }
        if (outputs.size != requiredOutputs) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Model session requires exactly $requiredOutputs output tensor(s), found ${outputs.size}",
            )
        }

        val expectedChunkDim = manifest.chunkSamples.toLong()
        for (input in inputs) {
            validateAudioTensor(input, "input", expectedChunkDim)?.let { return it }
        }
        for (output in outputs) {
            validateAudioTensor(output, "output", expectedChunkDim)?.let { return it }
        }

        val actualOutputNames = outputs.map { it.name }.toSet()
        if (actualOutputNames != expectedOutputNames) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Output tensor names $actualOutputNames do not match expected $expectedOutputNames",
            )
        }
        return ModelValidationResult.Valid
    }

    private fun validateAudioTensor(
        spec: TensorSpec,
        kind: String,
        expectedChunkDim: Long,
    ): ModelValidationResult.Invalid? {
        if (spec.name.isBlank()) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Tensor $kind name must not be blank",
            )
        }
        if (!spec.isFloat32) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Tensor $kind '${spec.name}' must be Float32",
            )
        }
        if (spec.shape.size != 3) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Tensor $kind '${spec.name}' must have rank 3 [1, 2, chunk_samples], found rank ${spec.shape.size}",
            )
        }
        if (spec.shape[0] != EXPECTED_BATCH ||
            spec.shape[1] != EXPECTED_CHANNELS ||
            spec.shape[2] != expectedChunkDim
        ) {
            return ModelValidationResult.Invalid(
                SeparationStatus.ERR_FORMAT_CORRUPT,
                "Tensor $kind '${spec.name}' shape ${spec.shape.contentToString()} does not match [1, 2, $expectedChunkDim]",
            )
        }
        return null
    }
}

object ModelFileVerifier {
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private val SHA256_REGEX = Regex("\\A[0-9a-f]{64}\\z")
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun isPathWithinRoot(rootDir: File, targetFile: File): Boolean {
        return try {
            val rawTarget = targetFile.toPath().toAbsolutePath().normalize()
            val rootPath = rootDir.toPath().toRealPath()
            if (!rawTarget.startsWith(rootPath)) {
                return false
            }
            // Reject any symlink along every path component below rootPath.
            var cursor = rootPath
            val rel = rootPath.relativize(rawTarget)
            for (part in rel) {
                cursor = cursor.resolve(part)
                if (Files.isSymbolicLink(cursor)) {
                    return false
                }
            }
            val targetPath = rawTarget.toRealPath(LinkOption.NOFOLLOW_LINKS)
            if (!Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                return false
            }
            targetPath.startsWith(rootPath)
        } catch (_: Exception) {
            false
        }
    }

    fun isDirectoryWithinRoot(rootDir: File, targetDir: File): Boolean {
        return try {
            val rawTarget = targetDir.toPath().toAbsolutePath().normalize()
            val rootPath = rootDir.toPath().toRealPath()
            if (!rawTarget.startsWith(rootPath)) {
                return false
            }
            var cursor = rootPath
            val rel = rootPath.relativize(rawTarget)
            for (part in rel) {
                cursor = cursor.resolve(part)
                if (Files.isSymbolicLink(cursor)) {
                    return false
                }
            }
            val targetPath = rawTarget.toRealPath(LinkOption.NOFOLLOW_LINKS)
            if (!Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                return false
            }
            targetPath.startsWith(rootPath)
        } catch (_: Exception) {
            false
        }
    }

    fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        val hash = digest.digest()
        val hex = CharArray(hash.size * 2)
        for (i in hash.indices) {
            val v = hash[i].toInt() and 0xFF
            hex[i * 2] = HEX_CHARS[v ushr 4]
            hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(hex)
    }

    /**
     * Mandatory full streaming SHA-256 verification.
     *
     * Metadata-only cache bypasses (size/mtime) are intentionally prohibited so in-place
     * same-size / same-mtime tampering is always detected.
     */
    fun verifyFileIntegrity(
        file: File,
        expectedSha256: String,
    ): Boolean {
        val path = file.toPath()
        if (Files.isSymbolicLink(path) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            !SHA256_REGEX.matches(expectedSha256) ||
            expectedSha256 == ModelManifestValidator.PLACEHOLDER_SHA256
        ) {
            return false
        }
        val actualSha256 = try {
            computeSha256Hex(file)
        } catch (_: Exception) {
            return false
        }
        return constantTimeEquals(actualSha256, expectedSha256)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.US_ASCII),
            b.toByteArray(StandardCharsets.US_ASCII),
        )
    }
}

object BuiltinModelPresets {
    fun umxhqVocalsV1(sha256: String): ModelManifestDto = ModelManifestDto(
        schemaVersion = 1,
        modelId = "umxhq_vocals_v1",
        sourceType = 1,
        license = ModelLicense.MIT,
        sampleRate = 44_100,
        chunkSamples = 264_600,
        overlapSamples = 44_100,
        minRamGb = 4,
        sha256 = sha256,
        nuancePitchConfThreshold = 0.75f,
    )

    fun htdemucsFp16WeightsV1(sha256: String): ModelManifestDto = ModelManifestDto(
        schemaVersion = 1,
        modelId = "htdemucs_fp16weights_v1",
        sourceType = 2,
        license = ModelLicense.MIT,
        sampleRate = 44_100,
        chunkSamples = 343_980,
        overlapSamples = 44_100,
        minRamGb = 6,
        sha256 = sha256,
        nuancePitchConfThreshold = 0.75f,
    )
}
