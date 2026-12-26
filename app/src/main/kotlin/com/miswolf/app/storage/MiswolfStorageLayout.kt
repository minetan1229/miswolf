package com.miswolf.app.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlin.math.ceil

/**
 * Pure-JVM storage layout definition, SSOT `song_id` computation, disk budget gate,
 * and durable atomic write helpers compliant with DD-5 §3.3 and §7.1.
 */
class MiswolfStorageLayout(filesDir: File) {
    val rootDir: File = File(filesDir, ROOT_DIR_NAME)
    val modelsDir: File = File(rootDir, MODELS_DIR_NAME)
    val songsDir: File = File(rootDir, SONGS_DIR_NAME)
    val takesDir: File = File(rootDir, TAKES_DIR_NAME)
    val soloTakesDir: File = File(takesDir, SOLO_DIR_NAME)
    val stagingDir: File = File(rootDir, STAGING_DIR_NAME)
    val deletingDir: File = File(rootDir, DELETING_DIR_NAME)
    val logsDir: File = File(rootDir, LOGS_DIR_NAME)

    fun modelDir(modelId: String): File = File(modelsDir, requireSafeSegment(modelId, "modelId"))

    fun songDir(songId: String): File = File(songsDir, requireSafeSegment(songId, "songId"))

    fun songInstFile(songId: String): File = File(songDir(songId), INST_PCM_FILE)

    fun songRefVocalFile(songId: String): File = File(songDir(songId), REF_VOCAL_PCM_FILE)

    fun songRefFeaturesFile(songId: String): File = File(songDir(songId), REF_FEATURES_BIN_FILE)

    fun songCoverFile(songId: String): File = File(songDir(songId), COVER_WEBP_FILE)

    fun songMetaFile(songId: String): File = File(songDir(songId), META_JSON_FILE)

    fun songTakesDir(songId: String): File = File(takesDir, requireSafeSegment(songId, "songId"))

    fun takeDir(songId: String, takeId: String): File =
        File(songTakesDir(songId), requireSafeSegment(takeId, "takeId"))

    fun takeUserPcmFile(songId: String, takeId: String): File =
        File(takeDir(songId, takeId), USER_PCM_FILE)

    fun takeSummaryFile(songId: String, takeId: String): File =
        File(takeDir(songId, takeId), TAKE_SUMMARY_JSON_FILE)

    fun soloTakeDir(takeId: String): File = File(soloTakesDir, requireSafeSegment(takeId, "takeId"))

    fun soloTakeUserPcmFile(takeId: String): File = File(soloTakeDir(takeId), USER_PCM_FILE)

    fun soloTakeSummaryFile(takeId: String): File = File(soloTakeDir(takeId), TAKE_SUMMARY_JSON_FILE)

    fun jobStagingDir(jobId: String): File = File(stagingDir, requireSafeSegment(jobId, "jobId"))

    fun jobStagingOutDir(jobId: String): File = File(jobStagingDir(jobId), OUT_DIR_NAME)

    fun jobCheckpointFile(jobId: String): File = File(jobStagingDir(jobId), CHECKPOINT_JSON_FILE)

    fun deletingSlotDir(uuid: String): File = File(deletingDir, requireSafeSegment(uuid, "uuid"))

    fun diagLogFile(index: Int): File {
        require(index in 0..1) { "diag log index must be 0 or 1, got $index" }
        return File(logsDir, "diag_$index.log")
    }

    companion object {
        const val ROOT_DIR_NAME = "miswolf"
        const val MODELS_DIR_NAME = "models"
        const val SONGS_DIR_NAME = "songs"
        const val TAKES_DIR_NAME = "takes"
        const val SOLO_DIR_NAME = "_solo"
        const val STAGING_DIR_NAME = "staging"
        const val DELETING_DIR_NAME = "deleting"
        const val LOGS_DIR_NAME = "logs"
        const val OUT_DIR_NAME = "out"

        const val INST_PCM_FILE = "inst.pcm"
        const val REF_VOCAL_PCM_FILE = "ref_vocal.pcm"
        const val REF_FEATURES_BIN_FILE = "ref_features.bin"
        const val COVER_WEBP_FILE = "cover.webp"
        const val META_JSON_FILE = "meta.json"
        const val USER_PCM_FILE = "user.pcm"
        const val TAKE_SUMMARY_JSON_FILE = "take_summary.json"
        const val CHECKPOINT_JSON_FILE = "checkpoint.json"

        const val SOURCE_TYPE_UMXHQ: Int = 1
        const val SOURCE_TYPE_HTDEMUCS: Int = 2

        private const val SAMPLE_RATE_44K: Double = 44_100.0
        private const val BYTES_PER_STEREO_F32_FRAME: Double = 8.0
        private const val UMXHQ_SPACE_MULTIPLIER: Double = 2.6
        private const val HTDEMUCS_SPACE_MULTIPLIER: Double = 3.6
        const val SPACE_SAFETY_MARGIN_BYTES: Long = 128L * 1024L * 1024L
        const val ORPHAN_TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L

        private val LOWER_HEX_SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        /**
         * Computes the SSOT `song_id` per DD-5 §7.1:
         * first 16 lowercase hex chars of `inputSha256` + `_` + `(totalSamples48k / 48L)`.
         */
        fun computeSongId(inputSha256: String, totalSamples48k: Long): String {
            require(LOWER_HEX_SHA256_REGEX.matches(inputSha256)) {
                "inputSha256 must be a 64-character lowercase hex string"
            }
            require(totalSamples48k >= 0L) {
                "totalSamples48k must be non-negative, got $totalSamples48k"
            }
            val durationMs = totalSamples48k / 48L
            return "${inputSha256.substring(0, 16)}_$durationMs"
        }

        /**
         * Computes minimum required free storage bytes before separation per DD-5 §3.3:
         * - `sourceType == 1` (`umxhq`): `ceil(estSec * 44100 * 8 * 2.6) + 128 MiB`
         * - `sourceType == 2` (`htdemucs`): `ceil(estSec * 44100 * 8 * 3.6) + 128 MiB`
         */
        fun requiredAvailableBytes(estimatedDurationSec: Double, sourceType: Int): Long {
            require(estimatedDurationSec.isFinite() && estimatedDurationSec >= 0.0) {
                "estimatedDurationSec must be finite and non-negative, got $estimatedDurationSec"
            }
            val multiplier = when (sourceType) {
                SOURCE_TYPE_UMXHQ -> UMXHQ_SPACE_MULTIPLIER
                SOURCE_TYPE_HTDEMUCS -> HTDEMUCS_SPACE_MULTIPLIER
                else -> throw IllegalArgumentException(
                    "Unsupported sourceType: $sourceType (expected 1 or 2)",
                )
            }
            val maxWorkingBytes = Long.MAX_VALUE - SPACE_SAFETY_MARGIN_BYTES
            val rawWorkingBytes = ceil(
                estimatedDurationSec * SAMPLE_RATE_44K * BYTES_PER_STEREO_F32_FRAME * multiplier,
            )
            if (!rawWorkingBytes.isFinite() || rawWorkingBytes >= maxWorkingBytes.toDouble()) {
                return Long.MAX_VALUE
            }
            val workingBytes = rawWorkingBytes.toLong()
            return if (workingBytes >= maxWorkingBytes) {
                Long.MAX_VALUE
            } else {
                workingBytes + SPACE_SAFETY_MARGIN_BYTES
            }
        }

        fun requireSafeSegment(segment: String, label: String): String {
            require(segment.isNotBlank()) { "$label must not be blank" }
            require(segment != "." && segment != "..") { "$label must not be a relative path segment: $segment" }
            require(!segment.contains('/') && !segment.contains('\\') && !segment.contains('\u0000')) {
                "$label contains illegal path characters: $segment"
            }
            return segment
        }

        fun fsyncFile(file: File) {
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        }

        fun fsyncDirectory(dir: File) {
            if (!dir.isDirectory) {
                throw IOException("Not a directory for fsync: ${dir.absolutePath}")
            }
            try {
                FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
                    channel.force(true)
                }
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystems may not support directory channel force.
            }
        }

        /**
         * Atomically writes [bytes] to [target] via `.tmp -> fsync -> rename -> fsync(dir)`.
         */
        fun atomicWriteBytes(target: File, bytes: ByteArray) {
            val parent = target.parentFile
                ?: throw IOException("Target file has no parent directory: ${target.absolutePath}")
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Failed to create parent directory: ${parent.absolutePath}")
            }

            val tmpFile = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
            var moved = false
            try {
                FileOutputStream(tmpFile, false).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                moveAtomically(tmpFile, target)
                moved = true
                fsyncDirectory(parent)
            } finally {
                if (!moved && tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }

        internal fun moveAtomically(source: File, target: File) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }
}
