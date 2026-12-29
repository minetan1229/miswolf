package com.miswolf.app.storage

import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.domain.contracts.ReferenceData
import com.miswolf.domain.contracts.SongMetaDto
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

sealed interface RefFeaturesResult {
    data class Regenerated(
        val referenceData: ReferenceData.Present,
        val outputFile: File,
    ) : RefFeaturesResult

    data class FallbackAbsent(
        val referenceData: ReferenceData.Absent,
        val reason: String,
    ) : RefFeaturesResult

    data class LeaseUnavailable(val songId: String) : RefFeaturesResult

    data class Failed(val statusCode: Int, val message: String) : RefFeaturesResult
}

/**
 * On-demand regenerator for corrupted or source-type-mismatched `ref_features.bin` (DD-5 §7.4).
 *
 * Triggered on `ERR_CRC_MISMATCH (-301)` .. `ERR_FORMAT_CORRUPT (-304)` or `source_type` mismatch.
 * Regenerates atomically via `ref_features.bin.<jobId>.tmp -> fsync -> rename -> fsync(dir)` while holding
 * `ActiveTakeLease(song_id)`. Falls back to [ReferenceData.Absent] when `ref_vocal.pcm` is missing.
 */
class RefFeaturesRegenerator(
    private val layout: MiswolfStorageLayout,
    private val leaseManager: ActiveTakeLeaseManager,
    private val audioEngineGateway: AudioEngineGateway,
    private val nextJobId: () -> Long = DEFAULT_JOB_ID_GENERATOR::incrementAndGet,
) {
    private val songLocks = ConcurrentHashMap<String, Any>()

    /**
     * Checks whether the native verification error code warrants `ref_features.bin` regeneration.
     */
    fun shouldRegenerate(
        verifyStatus: Int,
        expectedSourceType: Int? = null,
        actualSourceType: Int? = null,
    ): Boolean {
        val isCorruptStatus = verifyStatus == MwStatus.ERR_CRC_MISMATCH ||
            verifyStatus == MwStatus.ERR_VERSION_MISMATCH ||
            verifyStatus == MwStatus.ERR_NON_FINITE_DETECTED ||
            verifyStatus == MwStatus.ERR_FORMAT_CORRUPT
        val isSourceTypeMismatch = expectedSourceType != null &&
            actualSourceType != null &&
            expectedSourceType != actualSourceType
        return isCorruptStatus || isSourceTypeMismatch
    }

    /**
     * Regenerates `songs/<song_id>/ref_features.bin` from `ref_vocal.pcm` under `ActiveTakeLease(song_id)`.
     */
    fun regenerate(
        meta: SongMetaDto,
        takeStartMediaFrame: Long = 0L,
    ): RefFeaturesResult {
        val songLock = songLocks.computeIfAbsent(meta.songId) { Any() }
        return synchronized(songLock) {
            val songLease = leaseManager.acquire(ActiveTakeLeaseManager.songKey(meta.songId))
                ?: return@synchronized RefFeaturesResult.LeaseUnavailable(meta.songId)

            songLease.use {
                val songDir = layout.songDir(meta.songId)
                val refVocalFile = layout.songRefVocalFile(meta.songId)
                val songDirSafe = !Files.isSymbolicLink(songDir.toPath()) &&
                    Files.isDirectory(songDir.toPath(), LinkOption.NOFOLLOW_LINKS)
                val refVocalSafe = songDirSafe &&
                    !Files.isSymbolicLink(refVocalFile.toPath()) &&
                    Files.isRegularFile(refVocalFile.toPath(), LinkOption.NOFOLLOW_LINKS)
                if (!refVocalSafe) {
                    return@use RefFeaturesResult.FallbackAbsent(
                        referenceData = ReferenceData.Absent,
                        reason = "ref_vocal.pcm is absent for song_id=${meta.songId}",
                    )
                }

                val outFile = layout.songRefFeaturesFile(meta.songId)
                val jobId = nextJobId()
                val tmpFile = File(songDir, "${outFile.name}.$jobId.tmp")
                var moved = false

                try {
                    if (tmpFile.exists()) {
                        tmpFile.delete()
                    }
                    val status = audioEngineGateway.buildRefFeaturesBin(
                        jobId = jobId,
                        vocalPcmPath = refVocalFile.absolutePath,
                        sampleFormat = SAMPLE_FORMAT_PCM_I16_LE,
                        sourceType = meta.sourceType,
                        outBinPath = tmpFile.absolutePath,
                    )
                    if (status != MwStatus.OK) {
                        return@use RefFeaturesResult.Failed(
                            statusCode = status,
                            message = "buildRefFeaturesBin failed with status $status for song_id=${meta.songId}",
                        )
                    }

                    MiswolfStorageLayout.fsyncFile(tmpFile)
                    MiswolfStorageLayout.moveAtomically(tmpFile, outFile)
                    moved = true
                    MiswolfStorageLayout.fsyncDirectory(songDir)

                    RefFeaturesResult.Regenerated(
                        referenceData = ReferenceData.Present(
                            songId = meta.songId,
                            takeStartMediaFrame = takeStartMediaFrame,
                        ),
                        outputFile = outFile,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    RefFeaturesResult.Failed(
                        statusCode = MwStatus.ERR_IO_FAILED,
                        message = "Failed to regenerate ref_features.bin: ${e.message ?: e::class.java.simpleName}",
                    )
                } finally {
                    if (!moved && tmpFile.exists()) {
                        tmpFile.delete()
                    }
                }
            }
        }
    }

    companion object {
        const val SAMPLE_FORMAT_PCM_I16_LE: Int = 1
        private val DEFAULT_JOB_ID_GENERATOR = AtomicLong(1_000L)
    }
}
