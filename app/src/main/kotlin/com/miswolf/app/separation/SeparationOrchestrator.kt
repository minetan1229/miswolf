package com.miswolf.app.separation

import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.domain.contracts.ContractJson
import com.miswolf.domain.contracts.ModelManifestDto
import com.miswolf.domain.contracts.SeparationCheckpointDto
import com.miswolf.domain.contracts.SongMetaDto
import com.miswolf.separation.OnlineStereoCorrelation
import com.miswolf.separation.OrtSessionHolder
import com.miswolf.separation.SeparationChunkResult
import com.miswolf.separation.SeparationOpenResult
import com.miswolf.separation.SeparationThermalMode
import com.miswolf.separation.TukeyOlaMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.ceil

enum class SeparationThermalAction {
    NORMAL,
    LIGHT,
    PAUSE,
    SEVERE_STOP,
}

interface SeparationPauseController {
    fun pauseReasonOrNull(): PauseReason?
    fun onSeparationStopped() {}
    fun onNativeJobChanged(nativeJobId: Long) {}
    fun onActiveHolderChanged(holder: OrtSessionHolder?) {}
}

fun interface ThermalThrottleAdvisor {
    fun currentAction(): SeparationThermalAction
}

interface AudioPcm44kSource : Closeable {
    val estimatedDurationSeconds: Double
    val inputSha256: String

    /**
     * Exact total frames if already known (e.g., cached decode or test source); null when unknown
     * until EOF is reached during sequential streaming decode.
     */
    val knownTotalFrames44k: Long?
        get() = null

    fun skipFrames(frames: Long)

    /**
     * Reads up to [maxFrames] stereo interleaved float32 frames (44.1kHz) into [outInterleaved].
     * Returns the number of frames read, or `0` on EOF.
     */
    fun readFrames(outInterleaved: FloatArray, maxFrames: Int): Int
}

fun interface AvailableStorageProvider {
    fun availableBytes(directory: File): Long
}

class SeparationAbortException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

data class SeparationRequest(
    val jobId: Long,
    val jobKey: String,
    val stagingDir: File,
    val songsRootDir: File,
    val manifest: ModelManifestDto,
    val expectedInputSha256: String,
    val deletingRootDir: File? = null,
)

sealed interface SeparationOutcome {
    data class Completed(
        val songId: String,
        val meta: SongMetaDto,
        val songDir: File,
    ) : SeparationOutcome

    data class Paused(
        val reason: PauseReason,
        val checkpoint: SeparationCheckpointDto?,
    ) : SeparationOutcome

    data class Failed(
        val statusCode: Int,
        val message: String,
        val recommendUmxhqFallback: Boolean = false,
    ) : SeparationOutcome
}

/**
 * Pure Kotlin JVM separation orchestrator implementing DD-5 §3.3, §4, and §8.1.
 */
class SeparationOrchestrator(
    private val audioEngine: AudioEngineGateway,
    private val storageProvider: AvailableStorageProvider,
    private val sessionHolderFactory: (ModelManifestDto) -> OrtSessionHolder,
    private val checkpointStore: SeparationCheckpointStore = SeparationCheckpointStore(),
    private val pauseController: SeparationPauseController = NoOpPauseController,
    private val thermalAdvisor: ThermalThrottleAdvisor = ThermalThrottleAdvisor { SeparationThermalAction.NORMAL },
    private val onProgress: (completedChunks: Int, totalChunks: Int) -> Unit = { _, _ -> },
    private val onBeforeSeparationStart: () -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    suspend fun run(
        request: SeparationRequest,
        audioSourceFactory: () -> AudioPcm44kSource,
    ): SeparationOutcome {
        if (!LOWER_HEX_SHA256_REGEX.matches(request.expectedInputSha256)) {
            return SeparationOutcome.Failed(
                MwStatus.ERR_INVALID_ARG,
                "Invalid expectedInputSha256: must be 64-character lowercase hex",
            )
        }

        val manifest = request.manifest
        val stagingDir = request.stagingDir
        val songsRootDir = request.songsRootDir
        val outDir = File(stagingDir, SeparationCheckpointStore.OUT_DIR_NAME)

        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
            return SeparationOutcome.Failed(
                MwStatus.ERR_IO_FAILED,
                "Failed to create staging directory: ${stagingDir.absolutePath}",
            )
        }
        if (!songsRootDir.exists() && !songsRootDir.mkdirs()) {
            return SeparationOutcome.Failed(
                MwStatus.ERR_IO_FAILED,
                "Failed to create songs root directory: ${songsRootDir.absolutePath}",
            )
        }

        // Release optional UI caches (e.g., cover.webp LruCache) before opening ORT.
        onBeforeSeparationStart()

        var activeHolder: OrtSessionHolder? = null
        var lastSavedCheckpoint: SeparationCheckpointDto? = null
        var currentVocalsOut: FileOutputStream? = null
        var currentSecondaryOut: FileOutputStream? = null
        var hasUnsavedChunks = false
        var totalFrames44k = -1L
        var totalChunks = -1
        var completedChunks = 0
        var writtenFrames44k = 0L

        try {
            // Check existing checkpoint before opening ORT so finalizing can skip Step 3 completely.
            val resumePlan = checkpointStore.verifyAndRecoverForResume(
                stagingDir = stagingDir,
                expectedInputSha256 = request.expectedInputSha256,
                manifest = manifest,
            )

            if (resumePlan is ResumePlan.FinalizeOnly) {
                lastSavedCheckpoint = resumePlan.checkpoint
                val corr = computeCorrelationFromFile(File(stagingDir, SeparationCheckpointStore.VOCALS_FILE))
                return finalizeAndCommit(
                    request = request,
                    stagingDir = stagingDir,
                    outDir = outDir,
                    songsRootDir = songsRootDir,
                    corrLr = corr,
                    lastCheckpoint = lastSavedCheckpoint,
                )
            }

            // Open sequential decoder only when inference work remains.
            audioSourceFactory().use { source ->
                // Pre-flight storage gate per DD-5 §3.3 #1.
                val estSeconds = source.estimatedDurationSeconds.coerceAtLeast(0.0)
                val requiredBytes = computeRequiredStorageBytes(manifest.sourceType, estSeconds)
                val availableBytes = storageProvider.availableBytes(stagingDir)
                if (availableBytes < requiredBytes) {
                    return SeparationOutcome.Failed(
                        statusCode = MwStatus.ERR_DISK_FULL,
                        message = "Insufficient storage: available=$availableBytes bytes, required=$requiredBytes bytes",
                        recommendUmxhqFallback = false,
                    )
                }

                // Enforce 10-minute cap immediately when duration is already known.
                if (estSeconds > MAX_DURATION_SECONDS) {
                    return SeparationOutcome.Failed(
                        MwStatus.ERR_SONG_TOO_LONG,
                        "Song duration ${estSeconds}s exceeds maximum ${MAX_DURATION_SECONDS}s",
                    )
                }

                val chunkSamples = manifest.chunkSamples
                val overlapSamples = manifest.overlapSamples
                val hopSamples = TukeyOlaMath.computeHop(chunkSamples, overlapSamples)
                val correlation = OnlineStereoCorrelation()

                val resumeState = resumePlan as? ResumePlan.ResumeInferring

                if (resumeState != null) {
                    lastSavedCheckpoint = resumeState.checkpoint
                    totalFrames44k = resumeState.checkpoint.totalFrames44k
                    totalChunks = resumeState.checkpoint.totalChunks
                    completedChunks = resumeState.checkpoint.completedChunks
                    writtenFrames44k = resumeState.checkpoint.writtenFrames44k

                    if (totalFrames44k > MAX_DURATION_FRAMES_44K) {
                        return SeparationOutcome.Failed(
                            MwStatus.ERR_SONG_TOO_LONG,
                            "Song frames $totalFrames44k exceed maximum $MAX_DURATION_FRAMES_44K",
                        )
                    }

                    // Rebuild exact Welford correlation over previously committed vocals frames.
                    accumulateCorrelationFromFile(
                        correlation,
                        File(stagingDir, SeparationCheckpointStore.VOCALS_FILE),
                    )
                    source.skipFrames(completedChunks.toLong() * hopSamples.toLong())
                } else {
                    val knownTotal = source.knownTotalFrames44k
                    if (knownTotal != null) {
                        if (knownTotal <= 0L) {
                            return SeparationOutcome.Failed(
                                MwStatus.ERR_INVALID_ARG,
                                "Input audio has zero frames",
                            )
                        }
                        if (knownTotal > MAX_DURATION_FRAMES_44K) {
                            return SeparationOutcome.Failed(
                                MwStatus.ERR_SONG_TOO_LONG,
                                "Song frames $knownTotal exceed maximum $MAX_DURATION_FRAMES_44K",
                            )
                        }
                        totalFrames44k = knownTotal
                        totalChunks = TukeyOlaMath.computeTotalChunks(
                            totalFrames44k,
                            chunkSamples,
                            overlapSamples,
                        )
                    } else {
                        totalFrames44k = -1L
                        totalChunks = -1
                    }
                    completedChunks = 0
                    writtenFrames44k = 0L
                }

                // Check pause/thermal before allocating ORT session.
                checkImmediatePauseOrThermal()?.let { reason ->
                    return SeparationOutcome.Paused(reason, lastSavedCheckpoint)
                }

                val initialThermal = thermalAdvisor.currentAction()
                var currentThermalMode = if (initialThermal == SeparationThermalAction.LIGHT) {
                    SeparationThermalMode.LIGHT
                } else {
                    SeparationThermalMode.NORMAL
                }

                var holder = sessionHolderFactory(manifest)
                activeHolder = holder
                pauseController.onActiveHolderChanged(holder)
                val openResult = holder.open(currentThermalMode)
                if (openResult is SeparationOpenResult.Rejected) {
                    holder.close()
                    activeHolder = null
                    pauseController.onActiveHolderChanged(null)
                    return SeparationOutcome.Failed(
                        statusCode = openResult.statusCode,
                        message = openResult.reason,
                        recommendUmxhqFallback = openResult.statusCode == MwStatus.ERR_OUT_OF_MEMORY &&
                            manifest.sourceType == 2,
                    )
                }

                if (resumeState != null) {
                    holder.importOlaTail(0, resumeState.vocalsTailBytes)
                    if (manifest.sourceType == 2 && resumeState.noVocalsTailBytes != null) {
                        holder.importOlaTail(1, resumeState.noVocalsTailBytes)
                    }
                }

                val vocalsFile = File(stagingDir, SeparationCheckpointStore.VOCALS_FILE)
                val secondaryFile = if (manifest.sourceType == 1) {
                    File(stagingDir, SeparationCheckpointStore.ORIG_FILE)
                } else {
                    File(stagingDir, SeparationCheckpointStore.NO_VOCALS_FILE)
                }
                val appendMode = resumeState != null
                val vocalsOut = FileOutputStream(vocalsFile, appendMode)
                val secondaryOut = FileOutputStream(secondaryFile, appendMode)
                currentVocalsOut = vocalsOut
                currentSecondaryOut = secondaryOut

                val inputWindow = FloatArray(chunkSamples * 2)
                val readBuffer = FloatArray(hopSamples * 2)
                val scratchBuffer = FloatArray(maxOf(chunkSamples, hopSamples) * 2)
                val writeByteBuf = ByteBuffer.allocate(chunkSamples * 8).order(ByteOrder.LITTLE_ENDIAN)

                var validInputFrames = 0
                val initialBaseFrames = completedChunks.toLong() * hopSamples.toLong()
                if (resumeState == null) {
                    validInputFrames = readUpToFrames(
                        source = source,
                        dest = inputWindow,
                        destFrameOffset = 0,
                        maxFrames = chunkSamples,
                        scratchBuffer = scratchBuffer,
                        baseFramesRead = initialBaseFrames,
                    )
                    if (validInputFrames <= 0) {
                        return SeparationOutcome.Failed(
                            MwStatus.ERR_INVALID_ARG,
                            "Input audio has zero readable frames",
                        )
                    }
                } else {
                    // For a resumed run, the first `overlapSamples` frames of the next chunk overlap
                    // with the end of the previous chunk; re-read from `chunkIdx * hop`.
                    validInputFrames = readUpToFrames(
                        source = source,
                        dest = inputWindow,
                        destFrameOffset = 0,
                        maxFrames = chunkSamples,
                        scratchBuffer = scratchBuffer,
                        baseFramesRead = initialBaseFrames,
                    )
                }
                var totalFramesReadFromSource = initialBaseFrames + validInputFrames.toLong()

                var chunksSinceSave = 0
                var lastSaveTimeMs = clockMs()
                var chunkIdx = completedChunks

                while (true) {
                    // Check pause/thermal before executing chunk inference.
                    val pauseReason = checkImmediatePauseOrThermal()
                    if (pauseReason != null) {
                        if (pauseReason == PauseReason.TIMEOUT) {
                            holder.requestTerminate()
                            return SeparationOutcome.Paused(PauseReason.TIMEOUT, lastSavedCheckpoint)
                        }
                        vocalsOut.flush()
                        secondaryOut.flush()
                        val saved = if (hasUnsavedChunks && completedChunks > 0) {
                            val cp = buildCheckpointDto(
                                request = request,
                                stage = SeparationCheckpointStore.STAGE_INFERRING,
                                totalFrames44k = totalFrames44k,
                                completedChunks = completedChunks,
                                totalChunks = totalChunks,
                                writtenFrames44k = writtenFrames44k,
                            )
                            if (saveInferringCheckpointNonCancellable(stagingDir, cp, holder, manifest.sourceType)) {
                                hasUnsavedChunks = false
                                lastSavedCheckpoint = cp
                                cp
                            } else {
                                return SeparationOutcome.Paused(PauseReason.TIMEOUT, lastSavedCheckpoint)
                            }
                        } else {
                            lastSavedCheckpoint
                        }
                        return SeparationOutcome.Paused(pauseReason, saved)
                    }

                    // Determine if this chunk reaches EOF when totalFrames44k was initially unknown.
                    var eofAfterCurrentChunk = false
                    var nextReadFrames = 0
                    if (totalFrames44k < 0L) {
                        if (validInputFrames < chunkSamples) {
                            totalFrames44k = chunkIdx.toLong() * hopSamples.toLong() + validInputFrames.toLong()
                            totalChunks = chunkIdx + 1
                            eofAfterCurrentChunk = true
                        } else {
                            nextReadFrames = readUpToFrames(
                                source = source,
                                dest = readBuffer,
                                destFrameOffset = 0,
                                maxFrames = hopSamples,
                                scratchBuffer = scratchBuffer,
                                baseFramesRead = totalFramesReadFromSource,
                            )
                            totalFramesReadFromSource += nextReadFrames.toLong()
                            if (nextReadFrames <= 0) {
                                totalFrames44k = chunkIdx.toLong() * hopSamples.toLong() + validInputFrames.toLong()
                                totalChunks = chunkIdx + 1
                                eofAfterCurrentChunk = true
                            }
                        }
                    } else {
                        eofAfterCurrentChunk = (chunkIdx >= totalChunks - 1)
                    }

                    val effectiveTotalFrames = if (totalFrames44k > 0L) {
                        totalFrames44k
                    } else {
                        (chunkIdx.toLong() + 1L) * hopSamples.toLong() + validInputFrames.toLong()
                    }
                    val effectiveTotalChunks = if (totalChunks > 0) {
                        totalChunks
                    } else {
                        chunkIdx + 2
                    }

                    val chunkStartMs = clockMs()
                    val chunkResult = holder.runChunk(
                        chunkIdx = chunkIdx,
                        totalChunks = effectiveTotalChunks,
                        totalFrames = effectiveTotalFrames,
                        inputInterleaved = inputWindow,
                        inputValidFrames = validInputFrames,
                    )
                    val chunkDurationMs = (clockMs() - chunkStartMs).coerceAtLeast(0L)

                    when (chunkResult) {
                        is SeparationChunkResult.Error -> {
                            if (chunkResult.statusCode == MwStatus.ERR_CANCELLED) {
                                val reason = pauseController.pauseReasonOrNull() ?: PauseReason.USER_PAUSE
                                if (reason == PauseReason.TIMEOUT) {
                                    return SeparationOutcome.Paused(PauseReason.TIMEOUT, lastSavedCheckpoint)
                                }
                                val saved = if (hasUnsavedChunks && completedChunks > 0) {
                                    val cp = buildCheckpointDto(
                                        request = request,
                                        stage = SeparationCheckpointStore.STAGE_INFERRING,
                                        totalFrames44k = totalFrames44k,
                                        completedChunks = completedChunks,
                                        totalChunks = totalChunks,
                                        writtenFrames44k = writtenFrames44k,
                                    )
                                    vocalsOut.flush()
                                    secondaryOut.flush()
                                    if (saveInferringCheckpointNonCancellable(stagingDir, cp, holder, manifest.sourceType)) {
                                        hasUnsavedChunks = false
                                        lastSavedCheckpoint = cp
                                        cp
                                    } else {
                                        return SeparationOutcome.Paused(PauseReason.TIMEOUT, lastSavedCheckpoint)
                                    }
                                } else {
                                    lastSavedCheckpoint
                                }
                                return SeparationOutcome.Paused(reason, saved)
                            }
                            return SeparationOutcome.Failed(
                                statusCode = chunkResult.statusCode,
                                message = chunkResult.reason,
                                recommendUmxhqFallback = chunkResult.statusCode == MwStatus.ERR_OUT_OF_MEMORY &&
                                    manifest.sourceType == 2,
                            )
                        }

                        is SeparationChunkResult.Success -> {
                            val committedFrames = chunkResult.committedFrames
                            writeInterleavedFloatsLe(
                                out = vocalsOut,
                                buffer = writeByteBuf,
                                samples = chunkResult.vocalsInterleaved,
                                frameCount = committedFrames,
                            )
                            correlation.addInterleaved(chunkResult.vocalsInterleaved, committedFrames)

                            if (manifest.sourceType == 1) {
                                writeInterleavedFloatsLe(
                                    out = secondaryOut,
                                    buffer = writeByteBuf,
                                    samples = inputWindow,
                                    frameCount = committedFrames,
                                )
                            } else {
                                val noVocals = requireNotNull(chunkResult.noVocalsInterleaved) {
                                    "Missing noVocals output for source_type == 2"
                                }
                                writeInterleavedFloatsLe(
                                    out = secondaryOut,
                                    buffer = writeByteBuf,
                                    samples = noVocals,
                                    frameCount = committedFrames,
                                )
                            }

                            completedChunks = chunkIdx + 1
                            writtenFrames44k += committedFrames.toLong()
                            chunksSinceSave += 1
                            hasUnsavedChunks = true

                            val estimatedTotalChunks = if (totalChunks > 0) {
                                totalChunks
                            } else {
                                val estByDuration = if (estSeconds > 0.0) {
                                    TukeyOlaMath.computeTotalChunks(
                                        ceil(estSeconds * SAMPLE_RATE_44K.toDouble()).toLong().coerceAtLeast(1L),
                                        chunkSamples,
                                        overlapSamples,
                                    )
                                } else {
                                    completedChunks + 1
                                }
                                maxOf(completedChunks + 1, estByDuration)
                            }
                            onProgress(completedChunks, estimatedTotalChunks)

                            if (eofAfterCurrentChunk) {
                                break
                            }

                            // Prepare next input window by shifting overlap tail left.
                            val overlapFloatCount = overlapSamples * 2
                            System.arraycopy(
                                inputWindow,
                                hopSamples * 2,
                                inputWindow,
                                0,
                                overlapFloatCount,
                            )
                            if (totalFrames44k > 0L) {
                                val tailRead = readUpToFrames(
                                    source = source,
                                    dest = inputWindow,
                                    destFrameOffset = overlapSamples,
                                    maxFrames = hopSamples,
                                    scratchBuffer = scratchBuffer,
                                    baseFramesRead = totalFramesReadFromSource,
                                )
                                totalFramesReadFromSource += tailRead.toLong()
                                validInputFrames = overlapSamples + tailRead
                            } else {
                                System.arraycopy(readBuffer, 0, inputWindow, overlapFloatCount, nextReadFrames * 2)
                                validInputFrames = overlapSamples + nextReadFrames
                            }

                            // Periodic checkpointing: every 5 chunks or 30s (including streaming inputs).
                            val nowMs = clockMs()
                            if (chunksSinceSave >= CHECKPOINT_CHUNK_INTERVAL ||
                                nowMs - lastSaveTimeMs >= CHECKPOINT_TIME_INTERVAL_MS
                            ) {
                                if (pauseController.pauseReasonOrNull() == PauseReason.TIMEOUT) {
                                    holder.requestTerminate()
                                    return SeparationOutcome.Paused(PauseReason.TIMEOUT, lastSavedCheckpoint)
                                }
                                vocalsOut.flush()
                                secondaryOut.flush()
                                val cp = buildCheckpointDto(
                                    request = request,
                                    stage = SeparationCheckpointStore.STAGE_INFERRING,
                                    totalFrames44k = totalFrames44k,
                                    completedChunks = completedChunks,
                                    totalChunks = totalChunks,
                                    writtenFrames44k = writtenFrames44k,
                                )
                                if (saveInferringCheckpointNonCancellable(
                                        stagingDir = stagingDir,
                                        checkpoint = cp,
                                        holder = holder,
                                        sourceType = manifest.sourceType,
                                    )
                                ) {
                                    lastSavedCheckpoint = cp
                                    hasUnsavedChunks = false
                                    chunksSinceSave = 0
                                    lastSaveTimeMs = nowMs
                                } else {
                                    holder.requestTerminate()
                                    return SeparationOutcome.Paused(PauseReason.TIMEOUT, lastSavedCheckpoint)
                                }
                            }

                            // Thermal LIGHT pacing & thread-count switching per DD-5 §6 (both NORMAL<->LIGHT).
                            val thermalAction = thermalAdvisor.currentAction()
                            val targetThermalMode = when (thermalAction) {
                                SeparationThermalAction.LIGHT -> SeparationThermalMode.LIGHT
                                SeparationThermalAction.NORMAL -> SeparationThermalMode.NORMAL
                                else -> null
                            }
                            if (targetThermalMode != null && targetThermalMode != currentThermalMode) {
                                val vocalsTailBackup = holder.exportOlaTail(0)
                                val noVocalsTailBackup = if (manifest.sourceType == 2) {
                                    holder.exportOlaTail(1)
                                } else {
                                    null
                                }
                                holder.close()
                                activeHolder = null
                                pauseController.onActiveHolderChanged(null)

                                val nextHolder = sessionHolderFactory(manifest)
                                activeHolder = nextHolder
                                holder = nextHolder
                                pauseController.onActiveHolderChanged(nextHolder)
                                val reopenResult = nextHolder.open(targetThermalMode)
                                if (reopenResult is SeparationOpenResult.Rejected) {
                                    nextHolder.close()
                                    activeHolder = null
                                    pauseController.onActiveHolderChanged(null)
                                    return SeparationOutcome.Failed(
                                        statusCode = reopenResult.statusCode,
                                        message = reopenResult.reason,
                                        recommendUmxhqFallback = reopenResult.statusCode == MwStatus.ERR_OUT_OF_MEMORY &&
                                            manifest.sourceType == 2,
                                    )
                                }
                                nextHolder.importOlaTail(0, vocalsTailBackup)
                                if (manifest.sourceType == 2 && noVocalsTailBackup != null) {
                                    nextHolder.importOlaTail(1, noVocalsTailBackup)
                                }
                                currentThermalMode = targetThermalMode
                            }
                            if (thermalAction == SeparationThermalAction.LIGHT) {
                                val cooldownMs = ceil(chunkDurationMs * LIGHT_DELAY_RATIO).toLong()
                                    .coerceAtLeast(LIGHT_MIN_DELAY_MS)
                                delay(cooldownMs)
                            }

                            chunkIdx += 1
                        }
                    }
                }

                // Close output streams before final fsync & finalizing checkpoint.
                vocalsOut.flush()
                secondaryOut.flush()
                vocalsOut.close()
                secondaryOut.close()
                currentVocalsOut = null
                currentSecondaryOut = null

                // Release ORT session before native streaming finalization.
                holder.close()
                activeHolder = null
                pauseController.onActiveHolderChanged(null)

                if (pauseController.pauseReasonOrNull() == PauseReason.TIMEOUT) {
                    return SeparationOutcome.Paused(PauseReason.TIMEOUT, lastSavedCheckpoint)
                }

                val finalizingCheckpoint = buildCheckpointDto(
                    request = request,
                    stage = SeparationCheckpointStore.STAGE_FINALIZING,
                    totalFrames44k = totalFrames44k,
                    completedChunks = completedChunks,
                    totalChunks = totalChunks,
                    writtenFrames44k = writtenFrames44k,
                )
                withContext(NonCancellable) {
                    checkpointStore.saveCheckpointAtomic(
                        stagingDir = stagingDir,
                        checkpoint = finalizingCheckpoint,
                        vocalsTailBytes = null,
                        noVocalsTailBytes = null,
                    )
                }
                hasUnsavedChunks = false
                lastSavedCheckpoint = finalizingCheckpoint

                return finalizeAndCommit(
                    request = request,
                    stagingDir = stagingDir,
                    outDir = outDir,
                    songsRootDir = songsRootDir,
                    corrLr = correlation.correlation(),
                    lastCheckpoint = finalizingCheckpoint,
                )
            }
        } catch (e: CancellationException) {
            val reason = pauseController.pauseReasonOrNull()
            if (reason == PauseReason.TIMEOUT) {
                audioEngine.cancelJob(request.jobId)
                activeHolder?.requestTerminate()
            } else if (hasUnsavedChunks && completedChunks > 0 && activeHolder != null) {
                val holder = activeHolder
                val cp = buildCheckpointDto(
                    request = request,
                    stage = SeparationCheckpointStore.STAGE_INFERRING,
                    totalFrames44k = totalFrames44k,
                    completedChunks = completedChunks,
                    totalChunks = totalChunks,
                    writtenFrames44k = writtenFrames44k,
                )
                withContext(NonCancellable) {
                    try {
                        currentVocalsOut?.flush()
                        currentSecondaryOut?.flush()
                        saveInferringCheckpointNonCancellable(
                            stagingDir = stagingDir,
                            checkpoint = cp,
                            holder = holder,
                            sourceType = manifest.sourceType,
                        )
                    } catch (_: Exception) {
                        // Do not mask original CancellationException.
                    }
                }
            }
            throw e
        } catch (e: OutOfMemoryError) {
            activeHolder?.close()
            activeHolder = null
            return SeparationOutcome.Failed(
                statusCode = MwStatus.ERR_OUT_OF_MEMORY,
                message = e.message ?: "Out of memory during separation",
                recommendUmxhqFallback = manifest.sourceType == 2,
            )
        } catch (e: SeparationAbortException) {
            return SeparationOutcome.Failed(
                statusCode = e.statusCode,
                message = e.message ?: "Separation aborted",
            )
        } catch (e: IOException) {
            // Preserve stagingDir on IOException / ENOSPC per DD-5 §8.1.
            return SeparationOutcome.Failed(
                statusCode = MwStatus.ERR_IO_FAILED,
                message = e.message ?: "I/O error during separation",
            )
        } finally {
            closeQuietly(currentVocalsOut)
            closeQuietly(currentSecondaryOut)
            try {
                activeHolder?.close()
            } finally {
                pauseController.onActiveHolderChanged(null)
                pauseController.onSeparationStopped()
            }
        }
    }

    private fun finalizeAndCommit(
        request: SeparationRequest,
        stagingDir: File,
        outDir: File,
        songsRootDir: File,
        corrLr: Double,
        lastCheckpoint: SeparationCheckpointDto?,
    ): SeparationOutcome {
        val pauseReason = pauseController.pauseReasonOrNull()
        if (pauseReason != null) {
            if (pauseReason == PauseReason.TIMEOUT) {
                audioEngine.cancelJob(request.jobId)
            }
            return SeparationOutcome.Paused(pauseReason, lastCheckpoint)
        }

        if (!outDir.exists() && !outDir.mkdirs()) {
            return SeparationOutcome.Failed(
                MwStatus.ERR_IO_FAILED,
                "Failed to create staging out directory: ${outDir.absolutePath}",
            )
        }

        val manifest = request.manifest
        val origPath = if (manifest.sourceType == 1) {
            File(stagingDir, SeparationCheckpointStore.ORIG_FILE).absolutePath
        } else {
            null
        }
        val vocalsPath = File(stagingDir, SeparationCheckpointStore.VOCALS_FILE).absolutePath
        val noVocalsPath = if (manifest.sourceType == 2) {
            File(stagingDir, SeparationCheckpointStore.NO_VOCALS_FILE).absolutePath
        } else {
            null
        }

        val outTotalSamples48k = LongArray(1)
        pauseController.onNativeJobChanged(request.jobId)
        val status = try {
            audioEngine.finalizeSeparatedStems(
                jobId = request.jobId,
                orig44kPath = origPath,
                vocals44kPath = vocalsPath,
                noVocals44kPath = noVocalsPath,
                sourceType = manifest.sourceType,
                corrLr = corrLr,
                outDirPath = outDir.absolutePath,
                outTotalSamples48k = outTotalSamples48k,
            )
        } finally {
            pauseController.onNativeJobChanged(0L)
        }
        if (status != MwStatus.OK) {
            if (status == MwStatus.ERR_CANCELLED) {
                val reason = pauseController.pauseReasonOrNull() ?: PauseReason.USER_PAUSE
                return SeparationOutcome.Paused(reason, lastCheckpoint)
            }
            return SeparationOutcome.Failed(
                statusCode = status,
                message = "Native stem finalization failed with status $status",
            )
        }

        val totalSamples48k = outTotalSamples48k[0]
        if (totalSamples48k <= 0L) {
            return SeparationOutcome.Failed(
                MwStatus.ERR_INTERNAL,
                "Native finalization returned non-positive totalSamples48k=$totalSamples48k",
            )
        }

        val durationMs = totalSamples48k / 48L
        val songId = MiswolfStorageLayout.computeSongId(request.expectedInputSha256, totalSamples48k)
        val meta = SongMetaDto(
            schemaVersion = 1,
            songId = songId,
            sourceType = manifest.sourceType,
            modelId = manifest.modelId,
            totalSamples48k = totalSamples48k,
            durationMs = durationMs,
            inputSha256 = request.expectedInputSha256,
        )
        val metaBytes = SeparationCheckpointStore
            .encodeSongMetaJson(meta)
            .toByteArray(Charsets.UTF_8)

        val metaFile = File(outDir, SeparationCheckpointStore.META_FILE)
        SeparationCheckpointStore.writeAtomic(
            parentDir = outDir,
            targetFile = metaFile,
            bytes = metaBytes,
            fsyncParent = false,
        )

        // fsync remaining output files before atomic directory commit per DD-5 §3.3 #5.
        // meta.json was already fsynced by atomicWriteBytes above.
        val outFiles = outDir.listFiles() ?: emptyArray()
        for (file in outFiles) {
            if (file.isFile && file.name != SeparationCheckpointStore.META_FILE) {
                SeparationCheckpointStore.fsyncFile(file)
            }
        }
        SeparationCheckpointStore.fsyncDirectory(outDir)

        val targetSongDir = File(songsRootDir, songId)
        val canonicalRoot = songsRootDir.canonicalPath
        val canonicalTarget = targetSongDir.canonicalPath
        if (!canonicalTarget.startsWith(canonicalRoot + File.separator)) {
            return SeparationOutcome.Failed(
                MwStatus.ERR_INVALID_ARG,
                "Target song directory escapes songs root: $canonicalTarget",
            )
        }

        if (targetSongDir.exists()) {
            val backupDir = if (request.deletingRootDir != null) {
                if (!request.deletingRootDir.exists()) {
                    request.deletingRootDir.mkdirs()
                }
                File(request.deletingRootDir, "${songId}_${UUID.randomUUID()}")
            } else {
                File(songsRootDir, ".replacing_${songId}_${UUID.randomUUID()}")
            }
            SeparationCheckpointStore.moveReplacingAtomic(targetSongDir, backupDir)
            try {
                SeparationCheckpointStore.moveReplacingAtomic(outDir, targetSongDir)
            } catch (e: IOException) {
                // Rollback previous song directory if commit fails.
                try {
                    SeparationCheckpointStore.moveReplacingAtomic(backupDir, targetSongDir)
                } catch (_: IOException) {
                    // Best-effort rollback.
                }
                throw e
            }
            SeparationCheckpointStore.fsyncDirectory(songsRootDir)
            backupDir.deleteRecursively()
        } else {
            SeparationCheckpointStore.moveReplacingAtomic(outDir, targetSongDir)
            SeparationCheckpointStore.fsyncDirectory(songsRootDir)
        }

        return SeparationOutcome.Completed(
            songId = songId,
            meta = meta,
            songDir = targetSongDir,
        )
    }

    private suspend fun saveInferringCheckpointNonCancellable(
        stagingDir: File,
        checkpoint: SeparationCheckpointDto,
        holder: OrtSessionHolder,
        sourceType: Int,
    ): Boolean {
        return withContext(NonCancellable) {
            if (pauseController.pauseReasonOrNull() == PauseReason.TIMEOUT) {
                return@withContext false
            }
            val vocalsTail = holder.exportOlaTail(0)
            val noVocalsTail = if (sourceType == 2) holder.exportOlaTail(1) else null
            checkpointStore.saveCheckpointAtomic(
                stagingDir = stagingDir,
                checkpoint = checkpoint,
                vocalsTailBytes = vocalsTail,
                noVocalsTailBytes = noVocalsTail,
            )
            true
        }
    }

    private fun buildCheckpointDto(
        request: SeparationRequest,
        stage: String,
        totalFrames44k: Long,
        completedChunks: Int,
        totalChunks: Int,
        writtenFrames44k: Long,
    ): SeparationCheckpointDto {
        val manifest = request.manifest
        return SeparationCheckpointDto(
            schemaVersion = SeparationCheckpointStore.CHECKPOINT_SCHEMA_VERSION,
            jobId = request.jobKey,
            stage = stage,
            songId = null,
            modelId = manifest.modelId,
            modelSha256 = manifest.sha256,
            sourceType = manifest.sourceType,
            inputSha256 = request.expectedInputSha256,
            totalFrames44k = totalFrames44k,
            chunkSamples = manifest.chunkSamples,
            overlapSamples = manifest.overlapSamples,
            completedChunks = completedChunks,
            totalChunks = totalChunks,
            writtenFrames44k = writtenFrames44k,
            vocalsTailFile = SeparationCheckpointStore.VOCALS_TAIL_FILE,
            noVocalsTailFile = if (manifest.sourceType == 2) {
                SeparationCheckpointStore.NO_VOCALS_TAIL_FILE
            } else {
                null
            },
        )
    }

    private fun checkImmediatePauseOrThermal(): PauseReason? {
        pauseController.pauseReasonOrNull()?.let { return it }
        return when (thermalAdvisor.currentAction()) {
            SeparationThermalAction.PAUSE,
            SeparationThermalAction.SEVERE_STOP,
            -> PauseReason.THERMAL
            else -> null
        }
    }

    private fun readUpToFrames(
        source: AudioPcm44kSource,
        dest: FloatArray,
        destFrameOffset: Int,
        maxFrames: Int,
        scratchBuffer: FloatArray,
        baseFramesRead: Long,
    ): Int {
        if (maxFrames <= 0) return 0
        var totalRead = 0
        while (totalRead < maxFrames) {
            val remaining = maxFrames - totalRead
            val readBuf = if (totalRead == 0 && destFrameOffset == 0) {
                dest
            } else {
                scratchBuffer
            }
            val n = source.readFrames(readBuf, remaining)
            if (n <= 0) break
            if (readBuf !== dest) {
                System.arraycopy(readBuf, 0, dest, (destFrameOffset + totalRead) * 2, n * 2)
            }
            totalRead += n
            if (baseFramesRead + totalRead.toLong() > MAX_DURATION_FRAMES_44K) {
                throw SeparationAbortException(
                    MwStatus.ERR_SONG_TOO_LONG,
                    "Song exceeded maximum duration of 600s",
                )
            }
        }
        return totalRead
    }

    private fun writeInterleavedFloatsLe(
        out: FileOutputStream,
        buffer: ByteBuffer,
        samples: FloatArray,
        frameCount: Int,
    ) {
        if (frameCount <= 0) return
        val byteCount = frameCount * 8
        buffer.clear()
        for (i in 0 until frameCount * 2) {
            buffer.putFloat(samples[i])
        }
        out.write(buffer.array(), 0, byteCount)
    }

    private fun computeCorrelationFromFile(vocalsFile: File): Double {
        val corr = OnlineStereoCorrelation()
        accumulateCorrelationFromFile(corr, vocalsFile)
        return corr.correlation()
    }

    private fun accumulateCorrelationFromFile(correlation: OnlineStereoCorrelation, vocalsFile: File) {
        if (!vocalsFile.isFile) return
        val chunkFrames = 8_192
        val byteBuf = ByteArray(chunkFrames * 8)
        val wrapped = ByteBuffer.wrap(byteBuf).order(ByteOrder.LITTLE_ENDIAN)
        val floats = FloatArray(chunkFrames * 2)
        var carryover = 0
        FileInputStream(vocalsFile).use { input ->
            while (true) {
                val read = input.read(byteBuf, carryover, byteBuf.size - carryover)
                if (read <= 0) break
                val totalBytes = carryover + read
                val frames = totalBytes / 8
                val consumedBytes = frames * 8
                carryover = totalBytes - consumedBytes
                if (frames > 0) {
                    wrapped.clear()
                    wrapped.limit(consumedBytes)
                    for (i in 0 until frames * 2) {
                        floats[i] = wrapped.getFloat()
                    }
                    correlation.addInterleaved(floats, frames)
                }
                if (carryover > 0) {
                    System.arraycopy(byteBuf, consumedBytes, byteBuf, 0, carryover)
                }
            }
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        if (closeable == null) return
        try {
            closeable.close()
        } catch (_: IOException) {
            // Best-effort close on failure path.
        }
    }

    private object NoOpPauseController : SeparationPauseController {
        override fun pauseReasonOrNull(): PauseReason? = null
    }

    companion object {
        const val SAMPLE_RATE_44K = 44_100
        const val MAX_DURATION_SECONDS = 600.0
        const val MAX_DURATION_FRAMES_44K = 600L * 44_100L
        const val STORAGE_BUFFER_BYTES = 128L * 1024L * 1024L
        const val CHECKPOINT_CHUNK_INTERVAL = 5
        const val CHECKPOINT_TIME_INTERVAL_MS = 30_000L
        const val LIGHT_MIN_DELAY_MS = 250L
        const val LIGHT_DELAY_RATIO = 0.2

        private val LOWER_HEX_SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        fun computeRequiredStorageBytes(sourceType: Int, estimatedSeconds: Double): Long {
            return MiswolfStorageLayout.requiredAvailableBytes(
                estimatedDurationSec = estimatedSeconds.coerceAtLeast(0.0),
                sourceType = sourceType,
            )
        }
    }
}
