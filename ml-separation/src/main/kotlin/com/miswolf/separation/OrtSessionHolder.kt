package com.miswolf.separation

import com.miswolf.domain.contracts.ModelManifestDto
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

sealed interface SeparationOpenResult {
    data object Opened : SeparationOpenResult
    data class Rejected(val statusCode: Int, val reason: String) : SeparationOpenResult
}

sealed interface SeparationChunkResult {
    /**
     * Zero-allocation borrowed view over internal interleaved commit buffers.
     *
     * **Lifetime contract**: [vocalsInterleaved] and [noVocalsInterleaved] are reused across
     * chunks and invalidated on the next [OrtSessionHolder.runChunk] or [OrtSessionHolder.close]
     * call. Only the first `committedFrames * 2` elements contain valid PCM samples.
     */
    data class Success(
        val committedFrames: Int,
        val vocalsInterleaved: FloatArray,
        val noVocalsInterleaved: FloatArray?,
    ) : SeparationChunkResult

    data class Error(val statusCode: Int, val reason: String) : SeparationChunkResult
}

/**
 * Mutex-protected single-owner lifecycle wrapper for an [InferenceSession].
 *
 * Strictly serializes [open], [runChunk], OLA tail import/export, and idempotent [close]
 * under a single [ReentrantLock] to prevent use-after-free / SIGSEGV per DD-5 §3.1.
 *
 * [requestTerminate] does NOT acquire the inference [lock] so `PauseReason.TIMEOUT` can signal
 * cancellation within `< 500ms` without waiting for an in-flight chunk. A separate lightweight
 * [terminateLock] serializes [requestTerminate] strictly against native [InferenceSession.close]
 * to eliminate UAF windows without blocking [runChunk].
 *
 * Note on [close]: calling [close] while [runChunk] is in flight first signals termination and
 * then blocks on [lock] until the active chunk finishes and native `close()` completes.
 */
class OrtSessionHolder(
    val manifest: ModelManifestDto,
    private val modelPath: String,
    private val memoryProvider: DeviceMemoryProvider,
    private val sessionFactory: InferenceSessionFactory,
    private val physicalCores: Int = Runtime.getRuntime().availableProcessors(),
    private val modelsRootDir: File? = null,
) : Closeable {

    private val lock = ReentrantLock()
    private val terminateLock = Any()
    private val closed = AtomicBoolean(false)
    private val terminated = AtomicBoolean(false)

    @Volatile
    private var session: InferenceSession? = null
    private var activeThermalMode: SeparationThermalMode? = null

    private var inputPlanar: FloatArray? = null
    private var outVocalsPlanar: FloatArray? = null
    private var outNoVocalsPlanar: FloatArray? = null
    private var commitVocalsInterleaved: FloatArray? = null
    private var commitNoVocalsInterleaved: FloatArray? = null
    private var olaProcessor: TukeyOlaProcessor? = null

    fun open(
        thermalMode: SeparationThermalMode = SeparationThermalMode.NORMAL,
    ): SeparationOpenResult = lock.withLock {
        if (closed.get()) {
            return SeparationOpenResult.Rejected(
                SeparationStatus.ERR_INTERNAL,
                "OrtSessionHolder is already closed",
            )
        }
        if (terminated.get()) {
            return SeparationOpenResult.Rejected(
                SeparationStatus.ERR_CANCELLED,
                "OrtSessionHolder was terminated before open completed",
            )
        }
        if (session != null) {
            return if (activeThermalMode == thermalMode) {
                SeparationOpenResult.Opened
            } else {
                SeparationOpenResult.Rejected(
                    SeparationStatus.ERR_INVALID_ARG,
                    "Session already open with thermalMode=$activeThermalMode; close before reopening with $thermalMode",
                )
            }
        }

        val manifestValidation = ModelManifestValidator.validateManifest(manifest)
        if (manifestValidation is ModelValidationResult.Invalid) {
            return SeparationOpenResult.Rejected(
                manifestValidation.statusCode,
                manifestValidation.reason,
            )
        }

        if (modelsRootDir != null) {
            val targetFile = File(modelPath)
            if (!ModelFileVerifier.isPathWithinRoot(modelsRootDir, targetFile)) {
                return SeparationOpenResult.Rejected(
                    SeparationStatus.ERR_INVALID_ARG,
                    "Model path escapes allowed models root directory",
                )
            }
            if (!ModelFileVerifier.verifyFileIntegrity(targetFile, manifest.sha256)) {
                return SeparationOpenResult.Rejected(
                    SeparationStatus.ERR_FORMAT_CORRUPT,
                    "Model file integrity verification (SHA-256) failed",
                )
            }
        }

        val ramValidation = ModelManifestValidator.validateRamGate(
            manifest,
            memoryProvider.query(),
        )
        if (ramValidation is ModelValidationResult.Invalid) {
            return SeparationOpenResult.Rejected(
                ramValidation.statusCode,
                ramValidation.reason,
            )
        }

        val config = OrtSessionConfigFactory.create(thermalMode, physicalCores)
        var created: InferenceSession? = null
        try {
            created = sessionFactory.create(manifest, modelPath, config)
            if (terminated.get() || closed.get()) {
                closeSessionSafely(created)
                created = null
                return SeparationOpenResult.Rejected(
                    SeparationStatus.ERR_CANCELLED,
                    "Inference session open cancelled by terminate/close",
                )
            }

            val metadataValidation = ModelManifestValidator.validateSessionMetadata(
                manifest,
                created.inputSpecs,
                created.outputSpecs,
            )
            if (metadataValidation is ModelValidationResult.Invalid) {
                closeSessionSafely(created)
                created = null
                return SeparationOpenResult.Rejected(
                    metadataValidation.statusCode,
                    metadataValidation.reason,
                )
            }

            val chunkSamples = manifest.chunkSamples
            val stemCount = if (manifest.sourceType == 2) 2 else 1
            inputPlanar = FloatArray(chunkSamples * 2)
            outVocalsPlanar = FloatArray(chunkSamples * 2)
            outNoVocalsPlanar = if (stemCount == 2) FloatArray(chunkSamples * 2) else null
            commitVocalsInterleaved = FloatArray(chunkSamples * 2)
            commitNoVocalsInterleaved = if (stemCount == 2) FloatArray(chunkSamples * 2) else null
            olaProcessor = TukeyOlaProcessor(chunkSamples, manifest.overlapSamples, stemCount)

            synchronized(terminateLock) {
                if (terminated.get() || closed.get()) {
                    closeSessionSafely(created)
                    created = null
                    clearBuffersLocked()
                    return SeparationOpenResult.Rejected(
                        SeparationStatus.ERR_CANCELLED,
                        "Inference session open cancelled before activation",
                    )
                }
                session = created
                activeThermalMode = thermalMode
            }
            return SeparationOpenResult.Opened
        } catch (e: CancellationException) {
            closeSessionSafely(created)
            closeLocked()
            throw e
        } catch (e: OutOfMemoryError) {
            closeSessionSafely(created)
            closeLocked()
            return SeparationOpenResult.Rejected(
                SeparationStatus.ERR_OUT_OF_MEMORY,
                e.message ?: "Out of memory while opening inference session",
            )
        } catch (e: InferenceRuntimeException) {
            closeSessionSafely(created)
            closeLocked()
            val code = if (e.isCorruptModel) {
                SeparationStatus.ERR_FORMAT_CORRUPT
            } else {
                SeparationStatus.ERR_INTERNAL
            }
            return SeparationOpenResult.Rejected(
                code,
                e.message ?: "Inference session open failed",
            )
        } catch (e: RuntimeException) {
            closeSessionSafely(created)
            closeLocked()
            throw e
        }
    }

    fun runChunk(
        chunkIdx: Int,
        totalChunks: Int,
        totalFrames: Long,
        inputInterleaved: FloatArray,
        inputValidFrames: Int,
    ): SeparationChunkResult = lock.withLock {
        if (closed.get()) {
            return SeparationChunkResult.Error(
                SeparationStatus.ERR_INTERNAL,
                "OrtSessionHolder is closed",
            )
        }
        if (terminated.get()) {
            return SeparationChunkResult.Error(
                SeparationStatus.ERR_CANCELLED,
                "Inference session was terminated",
            )
        }
        val activeSession = session
        val inPlanar = inputPlanar
        val vocalsPlanar = outVocalsPlanar
        val vocalsCommit = commitVocalsInterleaved
        val ola = olaProcessor
        if (activeSession == null || inPlanar == null || vocalsPlanar == null ||
            vocalsCommit == null || ola == null
        ) {
            return SeparationChunkResult.Error(
                SeparationStatus.ERR_INTERNAL,
                "Inference session is not open",
            )
        }

        val chunkSamples = manifest.chunkSamples
        if (inputValidFrames < 0 || inputValidFrames > chunkSamples ||
            inputInterleaved.size < inputValidFrames * 2
        ) {
            return SeparationChunkResult.Error(
                SeparationStatus.ERR_INVALID_ARG,
                "Invalid inputValidFrames=$inputValidFrames for chunkSamples=$chunkSamples",
            )
        }

        // Pre-validate chunk geometry before invoking native inference or mutating OLA tails.
        try {
            TukeyOlaMath.computeCommitFrames(
                chunkIdx = chunkIdx,
                totalChunks = totalChunks,
                totalFrames = totalFrames,
                chunkSamples = chunkSamples,
                overlapSamples = manifest.overlapSamples,
            )
        } catch (e: IllegalArgumentException) {
            return SeparationChunkResult.Error(
                SeparationStatus.ERR_INVALID_ARG,
                e.message ?: "Invalid chunk parameters",
            )
        }

        val noVocalsPlanar = outNoVocalsPlanar
        val noVocalsCommit = commitNoVocalsInterleaved

        // De-interleave LRLR -> planar [L..., R...] with zero-padded tail when partial.
        for (i in 0 until inputValidFrames) {
            val base = i * 2
            inPlanar[i] = inputInterleaved[base]
            inPlanar[chunkSamples + i] = inputInterleaved[base + 1]
        }
        for (i in inputValidFrames until chunkSamples) {
            inPlanar[i] = 0f
            inPlanar[chunkSamples + i] = 0f
        }

        try {
            activeSession.run(inPlanar, vocalsPlanar, noVocalsPlanar, terminated)

            if (terminated.get()) {
                return SeparationChunkResult.Error(
                    SeparationStatus.ERR_CANCELLED,
                    "Inference session was terminated during chunk execution",
                )
            }

            val committedFrames = ola.processPlanarChunkToInterleaved(
                chunkIdx = chunkIdx,
                totalChunks = totalChunks,
                totalFrames = totalFrames,
                planarStem = vocalsPlanar,
                outInterleaved = vocalsCommit,
                stemIndex = 0,
            )
            if (noVocalsPlanar != null && noVocalsCommit != null) {
                ola.processPlanarChunkToInterleaved(
                    chunkIdx = chunkIdx,
                    totalChunks = totalChunks,
                    totalFrames = totalFrames,
                    planarStem = noVocalsPlanar,
                    outInterleaved = noVocalsCommit,
                    stemIndex = 1,
                )
            }

            return SeparationChunkResult.Success(
                committedFrames = committedFrames,
                vocalsInterleaved = vocalsCommit,
                noVocalsInterleaved = noVocalsCommit,
            )
        } catch (e: CancellationException) {
            closeLocked()
            throw e
        } catch (e: OutOfMemoryError) {
            closeLocked()
            return SeparationChunkResult.Error(
                SeparationStatus.ERR_OUT_OF_MEMORY,
                e.message ?: "Out of memory during inference",
            )
        } catch (e: InferenceRuntimeException) {
            closeLocked()
            val code = if (e.isCorruptModel) {
                SeparationStatus.ERR_FORMAT_CORRUPT
            } else {
                SeparationStatus.ERR_INTERNAL
            }
            return SeparationChunkResult.Error(
                code,
                e.message ?: "Inference execution failed",
            )
        }
    }

    /**
     * Non-blocking termination signal for `PauseReason.TIMEOUT` (< 500ms budget per DD-5 §4).
     * Synchronized strictly against native [close] via [terminateLock], never blocked by [runChunk].
     */
    fun requestTerminate() {
        terminated.set(true)
        synchronized(terminateLock) {
            val active = session ?: return
            try {
                active.requestTerminate()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort native terminate signal; session state is already marked terminated.
            }
        }
    }

    fun exportOlaTail(stemIndex: Int): ByteArray = lock.withLock {
        val ola = checkNotNull(olaProcessor) { "Inference session is not open" }
        ola.exportTailLittleEndian(stemIndex)
    }

    fun importOlaTail(stemIndex: Int, bytes: ByteArray) = lock.withLock {
        val ola = checkNotNull(olaProcessor) { "Inference session is not open" }
        ola.importTailLittleEndian(stemIndex, bytes)
    }

    fun isClosed(): Boolean = closed.get()

    /**
     * Idempotent close that signals any in-flight chunk to terminate and blocks until
     * native [InferenceSession.close] has completed for all concurrent callers.
     */
    override fun close() {
        requestTerminate()
        lock.withLock {
            closeLocked()
        }
    }

    private fun closeLocked() {
        closed.set(true)
        terminated.set(true)
        clearBuffersLocked()
        val activeSession: InferenceSession?
        synchronized(terminateLock) {
            activeSession = session
            session = null
            activeThermalMode = null
            closeSessionSafely(activeSession)
        }
    }

    private fun clearBuffersLocked() {
        inputPlanar = null
        outVocalsPlanar = null
        outNoVocalsPlanar = null
        commitVocalsInterleaved = null
        commitNoVocalsInterleaved = null
        olaProcessor = null
    }

    private fun closeSessionSafely(target: InferenceSession?) {
        if (target == null) return
        try {
            target.close()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Suppress non-cancellation close errors after marking holder closed.
        }
    }
}
