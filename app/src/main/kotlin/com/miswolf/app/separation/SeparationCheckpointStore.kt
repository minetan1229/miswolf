package com.miswolf.app.separation

import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.domain.contracts.ContractJson
import com.miswolf.domain.contracts.SongMetaDto
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import com.miswolf.domain.contracts.ModelManifestDto
import com.miswolf.domain.contracts.SeparationCheckpointDto
import com.miswolf.separation.TukeyOlaMath
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed interface ResumePlan {
    data object RestartFromZero : ResumePlan

    data class FinalizeOnly(
        val checkpoint: SeparationCheckpointDto,
    ) : ResumePlan

    data class ResumeInferring(
        val checkpoint: SeparationCheckpointDto,
        val vocalsTailBytes: ByteArray,
        val noVocalsTailBytes: ByteArray?,
    ) : ResumePlan {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ResumeInferring) return false
            if (checkpoint != other.checkpoint) return false
            if (!vocalsTailBytes.contentEquals(other.vocalsTailBytes)) return false
            if (noVocalsTailBytes == null && other.noVocalsTailBytes == null) return true
            if (noVocalsTailBytes == null || other.noVocalsTailBytes == null) return false
            return noVocalsTailBytes.contentEquals(other.noVocalsTailBytes)
        }

        override fun hashCode(): Int {
            var result = checkpoint.hashCode()
            result = 31 * result + vocalsTailBytes.contentHashCode()
            result = 31 * result + (noVocalsTailBytes?.contentHashCode() ?: 0)
            return result
        }
    }
}

/**
 * Atomic checkpoint persistence and crash-recovery verifier implementing DD-5 §4.
 *
 * Pure Kotlin JVM class with zero Android SDK dependencies.
 */
class SeparationCheckpointStore {

    fun saveCheckpointAtomic(
        stagingDir: File,
        checkpoint: SeparationCheckpointDto,
        vocalsTailBytes: ByteArray?,
        noVocalsTailBytes: ByteArray?,
    ) {
        require(checkpoint.schemaVersion == CHECKPOINT_SCHEMA_VERSION) {
            "Unsupported checkpoint schema_version: ${checkpoint.schemaVersion}"
        }
        require(checkpoint.sourceType == 1 || checkpoint.sourceType == 2) {
            "Unsupported source_type: ${checkpoint.sourceType}"
        }
        require(checkpoint.stage == STAGE_INFERRING || checkpoint.stage == STAGE_FINALIZING) {
            "Unsupported stage: ${checkpoint.stage}"
        }
        validateSafeFileName(checkpoint.vocalsTailFile, "vocals_tail_file")
        if (checkpoint.sourceType == 2) {
            val noVocalsTail = requireNotNull(checkpoint.noVocalsTailFile) {
                "no_vocals_tail_file is required for source_type == 2"
            }
            validateSafeFileName(noVocalsTail, "no_vocals_tail_file")
        }

        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
            throw IOException("Failed to create staging directory: ${stagingDir.absolutePath}")
        }

        // Step 1: fsync active .f32 stem files before updating tails or metadata.
        val stemFiles = requiredStemFiles(stagingDir, checkpoint.sourceType)
        for (stemFile in stemFiles) {
            if (!stemFile.isFile) {
                throw IOException("Required stem file missing during checkpoint save: ${stemFile.name}")
            }
            fsyncFile(stemFile)
        }

        // Step 2: When still inferring, atomically persist OLA tail files.
        if (checkpoint.stage != STAGE_FINALIZING) {
            val expectedTailBytes = checkpoint.overlapSamples.toLong() * BYTES_PER_STEREO_FLOAT_FRAME
            val vTail = requireNotNull(vocalsTailBytes) {
                "vocalsTailBytes must be provided when stage != finalizing"
            }
            require(vTail.size.toLong() == expectedTailBytes) {
                "Invalid vocalsTailBytes length: ${vTail.size}, expected $expectedTailBytes"
            }
            writeAtomic(
                parentDir = stagingDir,
                targetFile = File(stagingDir, checkpoint.vocalsTailFile),
                bytes = vTail,
                fsyncParent = false,
            )

            if (checkpoint.sourceType == 2) {
                val nvTail = requireNotNull(noVocalsTailBytes) {
                    "noVocalsTailBytes must be provided for source_type == 2 when stage != finalizing"
                }
                require(nvTail.size.toLong() == expectedTailBytes) {
                    "Invalid noVocalsTailBytes length: ${nvTail.size}, expected $expectedTailBytes"
                }
                writeAtomic(
                    parentDir = stagingDir,
                    targetFile = File(stagingDir, checkpoint.noVocalsTailFile!!),
                    bytes = nvTail,
                    fsyncParent = false,
                )
            }
        }

        // Step 3: Atomically write checkpoint.json and fsync stagingDir.
        val jsonBytes = encodeCheckpointJson(checkpoint).toByteArray(Charsets.UTF_8)
        writeAtomic(
            parentDir = stagingDir,
            targetFile = File(stagingDir, CHECKPOINT_FILE),
            bytes = jsonBytes,
            fsyncParent = true,
        )
    }

    fun verifyAndRecoverForResume(
        stagingDir: File,
        expectedInputSha256: String,
        manifest: ModelManifestDto,
    ): ResumePlan {
        if (!stagingDir.isDirectory) {
            return ResumePlan.RestartFromZero
        }
        val checkpointFile = File(stagingDir, CHECKPOINT_FILE)
        if (!checkpointFile.isFile) {
            return clearStagingAndRestart(stagingDir)
        }

        val checkpoint = try {
            val raw = checkpointFile.readText(Charsets.UTF_8)
            decodeCheckpointJson(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return clearStagingAndRestart(stagingDir)
        }

        if (!isHeaderValid(checkpoint, expectedInputSha256, manifest)) {
            return clearStagingAndRestart(stagingDir)
        }

        val stemFiles = requiredStemFiles(stagingDir, checkpoint.sourceType)

        return when (checkpoint.stage) {
            STAGE_FINALIZING -> {
                if (checkpoint.totalFrames44k <= 0L ||
                    checkpoint.totalChunks <= 0 ||
                    checkpoint.completedChunks != checkpoint.totalChunks ||
                    checkpoint.writtenFrames44k != checkpoint.totalFrames44k
                ) {
                    return clearStagingAndRestart(stagingDir)
                }
                val expectedBytes = safeMultiplyFramesToBytes(checkpoint.totalFrames44k)
                    ?: return clearStagingAndRestart(stagingDir)
                for (stemFile in stemFiles) {
                    if (!stemFile.isFile || stemFile.length() != expectedBytes) {
                        return clearStagingAndRestart(stagingDir)
                    }
                }
                ResumePlan.FinalizeOnly(checkpoint)
            }

            STAGE_INFERRING -> {
                val isStreaming = checkpoint.totalFrames44k == -1L && checkpoint.totalChunks == -1
                if (checkpoint.completedChunks <= 0 ||
                    (!isStreaming && checkpoint.completedChunks >= checkpoint.totalChunks)
                ) {
                    return clearStagingAndRestart(stagingDir)
                }
                val hop = checkpoint.chunkSamples - checkpoint.overlapSamples
                if (hop <= 0) {
                    return clearStagingAndRestart(stagingDir)
                }
                val expectedWrittenFrames = checkpoint.completedChunks.toLong() * hop.toLong()
                if (checkpoint.writtenFrames44k != expectedWrittenFrames) {
                    return clearStagingAndRestart(stagingDir)
                }
                val expectedStemBytes = safeMultiplyFramesToBytes(checkpoint.writtenFrames44k)
                    ?: return clearStagingAndRestart(stagingDir)
                val expectedTailBytes = checkpoint.overlapSamples.toLong() * BYTES_PER_STEREO_FLOAT_FRAME

                if (!isSafeFileName(checkpoint.vocalsTailFile)) {
                    return clearStagingAndRestart(stagingDir)
                }
                val vocalsTailFile = File(stagingDir, checkpoint.vocalsTailFile)
                if (!vocalsTailFile.isFile || vocalsTailFile.length() != expectedTailBytes) {
                    return clearStagingAndRestart(stagingDir)
                }

                val noVocalsTailFile: File? = if (checkpoint.sourceType == 2) {
                    val name = checkpoint.noVocalsTailFile ?: return clearStagingAndRestart(stagingDir)
                    if (!isSafeFileName(name)) {
                        return clearStagingAndRestart(stagingDir)
                    }
                    File(stagingDir, name).also { file ->
                        if (!file.isFile || file.length() != expectedTailBytes) {
                            return clearStagingAndRestart(stagingDir)
                        }
                    }
                } else {
                    null
                }

                // Verify and truncate oversized .f32 files left by a mid-chunk crash.
                for (stemFile in stemFiles) {
                    if (!stemFile.isFile || stemFile.length() < expectedStemBytes) {
                        return clearStagingAndRestart(stagingDir)
                    }
                    if (stemFile.length() > expectedStemBytes) {
                        try {
                            truncateAndFsync(stemFile, expectedStemBytes)
                        } catch (_: IOException) {
                            return clearStagingAndRestart(stagingDir)
                        }
                    }
                }

                val vocalsTailBytes = try {
                    vocalsTailFile.readBytes()
                } catch (_: IOException) {
                    return clearStagingAndRestart(stagingDir)
                }
                if (vocalsTailBytes.size.toLong() != expectedTailBytes || !allFloatsFinite(vocalsTailBytes)) {
                    return clearStagingAndRestart(stagingDir)
                }

                val noVocalsTailBytes = if (noVocalsTailFile != null) {
                    val bytes = try {
                        noVocalsTailFile.readBytes()
                    } catch (_: IOException) {
                        return clearStagingAndRestart(stagingDir)
                    }
                    if (bytes.size.toLong() != expectedTailBytes || !allFloatsFinite(bytes)) {
                        return clearStagingAndRestart(stagingDir)
                    }
                    bytes
                } else {
                    null
                }

                ResumePlan.ResumeInferring(
                    checkpoint = checkpoint,
                    vocalsTailBytes = vocalsTailBytes,
                    noVocalsTailBytes = noVocalsTailBytes,
                )
            }

            else -> clearStagingAndRestart(stagingDir)
        }
    }

    fun clearStagingContents(stagingDir: File) {
        if (!stagingDir.isDirectory) return
        val children = stagingDir.listFiles() ?: return
        for (child in children) {
            child.deleteRecursively()
        }
    }

    private fun clearStagingAndRestart(stagingDir: File): ResumePlan.RestartFromZero {
        clearStagingContents(stagingDir)
        return ResumePlan.RestartFromZero
    }

    private fun isHeaderValid(
        checkpoint: SeparationCheckpointDto,
        expectedInputSha256: String,
        manifest: ModelManifestDto,
    ): Boolean {
        if (checkpoint.schemaVersion != CHECKPOINT_SCHEMA_VERSION) return false
        if (checkpoint.inputSha256 != expectedInputSha256) return false
        if (checkpoint.modelId != manifest.modelId) return false
        if (checkpoint.modelSha256 != manifest.sha256) return false
        if (checkpoint.sourceType != manifest.sourceType) return false
        if (checkpoint.sourceType != 1 && checkpoint.sourceType != 2) return false
        if (checkpoint.chunkSamples != manifest.chunkSamples) return false
        if (checkpoint.overlapSamples != manifest.overlapSamples) return false

        val isStreamingInferring = checkpoint.stage == STAGE_INFERRING &&
            checkpoint.totalFrames44k == -1L &&
            checkpoint.totalChunks == -1
        if (isStreamingInferring) {
            return checkpoint.completedChunks > 0
        }

        if (checkpoint.totalFrames44k <= 0L) return false
        if (checkpoint.completedChunks <= 0 || checkpoint.completedChunks > checkpoint.totalChunks) return false

        val expectedTotalChunks = try {
            TukeyOlaMath.computeTotalChunks(
                totalFrames = checkpoint.totalFrames44k,
                chunkSamples = checkpoint.chunkSamples,
                overlapSamples = checkpoint.overlapSamples,
            )
        } catch (_: IllegalArgumentException) {
            return false
        }
        return checkpoint.totalChunks == expectedTotalChunks
    }

    private fun requiredStemFiles(stagingDir: File, sourceType: Int): List<File> {
        val vocals = File(stagingDir, VOCALS_FILE)
        val secondary = if (sourceType == 1) {
            File(stagingDir, ORIG_FILE)
        } else {
            File(stagingDir, NO_VOCALS_FILE)
        }
        return listOf(vocals, secondary)
    }

    private fun safeMultiplyFramesToBytes(frames: Long): Long? {
        if (frames < 0L || frames > Long.MAX_VALUE / BYTES_PER_STEREO_FLOAT_FRAME) {
            return null
        }
        return frames * BYTES_PER_STEREO_FLOAT_FRAME
    }

    private fun allFloatsFinite(bytes: ByteArray): Boolean {
        if (bytes.size % 4 != 0) return false
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val floatCount = bytes.size / 4
        for (i in 0 until floatCount) {
            if (!buffer.getFloat().isFinite()) {
                return false
            }
        }
        return true
    }

    companion object {
        internal fun encodeSongMetaJson(meta: SongMetaDto): String {
            val obj = buildJsonObject {
                put("schema_version", meta.schemaVersion)
                put("song_id", meta.songId)
                put("source_type", meta.sourceType)
                put("model_id", meta.modelId)
                put("total_samples_48k", meta.totalSamples48k)
                put("duration_ms", meta.durationMs)
                put("input_sha256", meta.inputSha256)
            }
            return ContractJson.strict.encodeToString(JsonObject.serializer(), obj)
        }

        const val CHECKPOINT_SCHEMA_VERSION = 1
        const val BYTES_PER_STEREO_FLOAT_FRAME = 8L
        const val STAGE_INFERRING = "inferring"
        const val STAGE_FINALIZING = "finalizing"

        const val VOCALS_FILE = "vocals_44k.f32"
        const val ORIG_FILE = "orig_44k.f32"
        const val NO_VOCALS_FILE = "no_vocals_44k.f32"
        const val VOCALS_TAIL_FILE = "ola_tail_vocals.bin"
        const val NO_VOCALS_TAIL_FILE = "ola_tail_no_vocals.bin"
        const val CHECKPOINT_FILE = "checkpoint.json"
        const val META_FILE = "meta.json"
        const val OUT_DIR_NAME = "out"

        fun isSafeFileName(name: String): Boolean {
            return name.isNotBlank() &&
                !name.contains('/') &&
                !name.contains('\\') &&
                !name.contains('\u0000') &&
                !name.contains("..") &&
                name != "."
        }

        private fun validateSafeFileName(name: String, fieldName: String) {
            require(isSafeFileName(name)) { "Invalid $fieldName: '$name'" }
        }

        fun writeAtomic(
            parentDir: File,
            targetFile: File,
            bytes: ByteArray,
            fsyncParent: Boolean,
        ) {
            val resolvedTarget = if (targetFile.parentFile == parentDir) {
                targetFile
            } else {
                File(parentDir, targetFile.name)
            }
            MiswolfStorageLayout.atomicWriteBytes(resolvedTarget, bytes)
        }

        fun moveReplacingAtomic(source: File, target: File) {
            MiswolfStorageLayout.moveAtomically(source, target)
        }

        fun fsyncFile(file: File) {
            MiswolfStorageLayout.fsyncFile(file)
        }

        fun fsyncDirectory(dir: File) {
            MiswolfStorageLayout.fsyncDirectory(dir)
        }

        private fun truncateAndFsync(file: File, targetLength: Long) {
            RandomAccessFile(file, "rw").use { raf ->
                val channel = raf.channel
                channel.truncate(targetLength)
                channel.force(true)
            }
        }
    }

    internal fun encodeCheckpointJson(dto: SeparationCheckpointDto): String {
        val obj = buildJsonObject {
            put("schema_version", dto.schemaVersion)
            put("job_id", dto.jobId)
            put("stage", dto.stage)
            if (dto.songId != null) put("song_id", dto.songId)
            put("model_id", dto.modelId)
            put("model_sha256", dto.modelSha256)
            put("source_type", dto.sourceType)
            put("input_sha256", dto.inputSha256)
            put("total_frames_44k", dto.totalFrames44k)
            put("chunk_samples", dto.chunkSamples)
            put("overlap_samples", dto.overlapSamples)
            put("completed_chunks", dto.completedChunks)
            put("total_chunks", dto.totalChunks)
            put("written_frames_44k", dto.writtenFrames44k)
            put("vocals_tail_file", dto.vocalsTailFile)
            if (dto.noVocalsTailFile != null) put("no_vocals_tail_file", dto.noVocalsTailFile)
        }
        return ContractJson.strict.encodeToString(JsonObject.serializer(), obj)
    }

    internal fun decodeCheckpointJson(raw: String): SeparationCheckpointDto {
        val obj = ContractJson.persistentRead.parseToJsonElement(raw).jsonObject
        fun reqStr(key: String): String =
            obj[key]?.jsonPrimitive?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing string field: $key")
        fun optStr(key: String): String? =
            obj[key]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
        fun reqInt(key: String): Int =
            obj[key]?.jsonPrimitive?.intOrNull
                ?: throw IllegalArgumentException("Missing int field: $key")
        fun reqLong(key: String): Long =
            obj[key]?.jsonPrimitive?.longOrNull
                ?: throw IllegalArgumentException("Missing long field: $key")
        return SeparationCheckpointDto(
            schemaVersion = reqInt("schema_version"),
            jobId = reqStr("job_id"),
            stage = reqStr("stage"),
            songId = optStr("song_id"),
            modelId = reqStr("model_id"),
            modelSha256 = reqStr("model_sha256"),
            sourceType = reqInt("source_type"),
            inputSha256 = reqStr("input_sha256"),
            totalFrames44k = reqLong("total_frames_44k"),
            chunkSamples = reqInt("chunk_samples"),
            overlapSamples = reqInt("overlap_samples"),
            completedChunks = reqInt("completed_chunks"),
            totalChunks = reqInt("total_chunks"),
            writtenFrames44k = reqLong("written_frames_44k"),
            vocalsTailFile = reqStr("vocals_tail_file"),
            noVocalsTailFile = optStr("no_vocals_tail_file"),
        )
    }

}
