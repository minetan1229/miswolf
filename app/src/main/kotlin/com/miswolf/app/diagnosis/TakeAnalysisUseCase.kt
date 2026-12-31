package com.miswolf.app.diagnosis

import com.miswolf.app.diagnostics.DiagnosticRingLogger
import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.DirectByteBufferBinaryReader
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.domain.contracts.BinaryParseResult
import com.miswolf.domain.contracts.CalibrationProfileDto
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.RefFeaturesBinaryParser
import com.miswolf.domain.diagnosis.Tier0GuardInput
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Real measured capture statistics produced by `stopAndFinalize()` for a newly recorded take.
 */
data class PendingTakeCapture(
    val takeId: String,
    val mode: SingMode,
    val songId: String?,
    val userPcmPath: String,
    val takeStartMediaFrame: Long,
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
    val calibration: CalibrationProfileDto? = null,
    val createdAtUtc: String = Instant.now().toString(),
)

/**
 * Process-local handoff buffer connecting `SingViewModel.stopRecordingAndNavigate()` to
 * `DiagnosisViewModel` without losing measured `Tier0GuardInput` metrics across navigation.
 */
class PendingTakeAnalysisStore {
    private val pending = ConcurrentHashMap<String, PendingTakeCapture>()

    fun put(capture: PendingTakeCapture) {
        pending[capture.takeId] = capture
    }

    fun take(takeId: String): PendingTakeCapture? = pending.remove(takeId)

    fun peek(takeId: String): PendingTakeCapture? = pending[takeId]
}

sealed interface TakeAnalysisOutcome {
    data class Success(
        val result: DiagnosisPipelineResult,
        val totalDurationMs: Long,
        val hasUserPcm: Boolean,
        val hasSongAudio: Boolean,
    ) : TakeAnalysisOutcome

    data class Failure(
        val statusCode: Int,
        val message: String,
    ) : TakeAnalysisOutcome
}

/**
 * End-to-end take analysis use case:
 * `extractUserTakeFeatures()` -> `DirectByteBufferBinaryReader` -> `RefFeaturesBinaryParser`
 * -> `DiagnosisAnalysisPipeline.analyzeStrict()` -> `TakeSummaryRepository.saveSummary()`.
 */
class TakeAnalysisUseCase(
    private val gateway: AudioEngineGateway,
    private val layout: MiswolfStorageLayout,
    private val pipeline: DiagnosisAnalysisPipeline,
    private val summaryRepository: TakeSummaryRepository,
    private val pendingStore: PendingTakeAnalysisStore,
    private val logger: DiagnosticRingLogger = DiagnosticRingLogger.shared,
) {
    private val jobIdGenerator = AtomicLong(1_000L)
    private val bufferLock = Any()
    private val reusableDirectBuffer: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(DIRECT_BUFFER_CAPACITY_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    }

    fun analyzePendingTake(
        takeId: String,
        mode: SingMode,
        songId: String?,
        engineHandle: Long,
        waveformWidth: Int = DEFAULT_WAVEFORM_WIDTH,
    ): TakeAnalysisOutcome {
        val capture = pendingStore.peek(takeId)
            ?: return TakeAnalysisOutcome.Failure(
                statusCode = MwStatus.ERR_INVALID_STATE,
                message = "解析対象の録音データが見つかりませんでした。",
            )

        val pcmFile = File(capture.userPcmPath)
        if (!pcmFile.exists() || !pcmFile.isFile || pcmFile.length() <= 0L) {
            return TakeAnalysisOutcome.Failure(
                statusCode = MwStatus.ERR_IO_FAILED,
                message = "録音音声ファイルを読み込めませんでした。",
            )
        }

        val userFeatures = synchronized(bufferLock) {
            val directBuf = reusableDirectBuffer
            directBuf.clear()
            val writtenBytes = IntArray(1)
            val jobId = jobIdGenerator.incrementAndGet()
            val extractStatus = gateway.extractUserTakeFeatures(
                handle = engineHandle,
                jobId = jobId,
                userPcmPath = capture.userPcmPath,
                noiseFloorDbfs = capture.noiseFloorDbfs,
                agcSuspected = capture.agcSuspected,
                outDirectBuf = directBuf,
                outWrittenBytes = writtenBytes,
            )
            if (extractStatus != MwStatus.OK) {
                logger.warn(TAG, "extractUserTakeFeatures failed: status=$extractStatus takeId=$takeId")
                return TakeAnalysisOutcome.Failure(
                    statusCode = extractStatus,
                    message = "音声特徴量の抽出に失敗しました。",
                )
            }

            val length = writtenBytes[0]
            if (length <= 0 || length > DIRECT_BUFFER_CAPACITY_BYTES) {
                return TakeAnalysisOutcome.Failure(
                    statusCode = MwStatus.ERR_FORMAT_CORRUPT,
                    message = "特徴量バイナリのサイズが不正です。",
                )
            }

            when (
                val parsed = RefFeaturesBinaryParser.parse(
                    reader = DirectByteBufferBinaryReader(directBuf, length),
                    expectedSourceMask = SOURCE_MASK_USER,
                    verifyCrc32 = false,
                )
            ) {
                is BinaryParseResult.Success -> parsed.features
                is BinaryParseResult.Failure -> {
                    logger.warn(TAG, "User features parse failed: ${parsed.statusCode} (${parsed.reason})")
                    return TakeAnalysisOutcome.Failure(
                        statusCode = parsed.statusCode,
                        message = "音声特徴量データの検証に失敗しました。",
                    )
                }
            }
        }

        val refFeatures = if (mode == SingMode.KARAOKE && !songId.isNullOrBlank()) {
            loadRefFeatures(songId)
        } else {
            null
        }

        val voicedDurationMs = resolveVoicedDurationMs(capture, userFeatures)
        val tier0Input = Tier0GuardInput(
            recordedSamples = capture.recordedSamples.coerceAtLeast(userFeatures.totalSamples),
            discontinuitySamples = capture.discontinuitySamples.coerceAtLeast(0L),
            nonFiniteCount = capture.nonFiniteCount.coerceAtLeast(0L),
            voicedDurationMs = voicedDurationMs,
            rawClipRatio = capture.rawClipRatio,
            clipRatioVoiced = capture.clipRatioVoiced,
            agcSuspected = capture.agcSuspected,
            hpfSuspected = capture.hpfSuspected,
            noiseFloorDbfs = capture.noiseFloorDbfs,
            floorClampRatio = capture.floorClampRatio,
            isBtMic = capture.isBtMic,
        )

        val rms100fps = extractRmsChannel(userFeatures)
        val analysis = pipeline.analyzeStrict(
            userFeatures = userFeatures,
            refFeatures = refFeatures,
            rmsDbfs100fps = rms100fps,
            waveformWidth = waveformWidth,
            takeId = takeId,
            songId = songId,
            createdAtUtc = capture.createdAtUtc,
            takeStartMediaFrame = capture.takeStartMediaFrame,
            tier0Input = tier0Input,
            calibration = capture.calibration,
        )

        if (!persistSummary(analysis.summary)) {
            return TakeAnalysisOutcome.Failure(
                statusCode = MwStatus.ERR_IO_FAILED,
                message = "診断結果の保存に失敗しました。",
            )
        }
        pendingStore.take(takeId)

        val durationMs = (userFeatures.totalSamples / FRAMES_PER_MS).coerceAtLeast(1L)
        val hasSongAudio = mode == SingMode.KARAOKE && !songId.isNullOrBlank() && runCatching {
            val safeSong = MiswolfStorageLayout.requireSafeSegment(songId, "songId")
            val instFile = layout.songInstFile(safeSong)
            val refVocalFile = layout.songRefVocalFile(safeSong)
            isNonEmptyRegularNonSymlink(instFile) && isNonEmptyRegularNonSymlink(refVocalFile)
        }.getOrDefault(false)

        return TakeAnalysisOutcome.Success(
            result = analysis,
            totalDurationMs = durationMs,
            hasUserPcm = pcmFile.exists(),
            hasSongAudio = hasSongAudio,
        )
    }

    private fun loadRefFeatures(songId: String): ExtractedFeaturesDto? {
        val refFile = runCatching {
            val safeSong = MiswolfStorageLayout.requireSafeSegment(songId, "songId")
            layout.songRefFeaturesFile(safeSong)
        }.getOrNull() ?: return null
        val fileLength = refFile.length()
        if (!refFile.exists() || !refFile.isFile || fileLength <= 0L || fileLength > DIRECT_BUFFER_CAPACITY_BYTES) {
            return null
        }
        return synchronized(bufferLock) {
            val buf = reusableDirectBuffer
            buf.clear()
            buf.limit(fileLength.toInt())
            val readTotal = runCatching {
                FileInputStream(refFile).channel.use { channel ->
                    var total = 0
                    while (buf.hasRemaining()) {
                        val n = channel.read(buf)
                        if (n <= 0) break
                        total += n
                    }
                    total
                }
            }.getOrNull() ?: return@synchronized null
            if (readTotal <= 0) return@synchronized null
            buf.flip()
            when (
                val parsed = RefFeaturesBinaryParser.parse(
                    reader = DirectByteBufferBinaryReader(buf, readTotal),
                    expectedSourceMask = SOURCE_MASK_REF,
                    verifyCrc32 = true,
                )
            ) {
                is BinaryParseResult.Success -> parsed.features
                is BinaryParseResult.Failure -> {
                    logger.warn(TAG, "Ref features parse failed for $songId: ${parsed.statusCode}")
                    null
                }
            }
        }
    }

    private fun persistSummary(summary: DiagnosisSummaryDto): Boolean {
        return runCatching {
            summaryRepository.saveSummary(summary)
            true
        }.getOrElse { err ->
            logger.warn(TAG, "Failed to persist summary for ${summary.takeId}: ${err.javaClass.simpleName}")
            false
        }
    }

    private fun resolveVoicedDurationMs(
        capture: PendingTakeCapture,
        features: ExtractedFeaturesDto,
    ): Long {
        var voicedFrames = 0
        val count = minOf(features.frameCount, features.frameFlags.size)
        for (i in 0 until count) {
            if ((features.frameFlags[i].toInt() and MwFrameFlags.FLAG_VOICED) != 0) {
                voicedFrames++
            }
        }
        val fromFeatures = voicedFrames * FRAME_MS
        return if (fromFeatures > 0L) fromFeatures else capture.voicedDurationMs.coerceAtLeast(0L)
    }

    private fun extractRmsChannel(features: ExtractedFeaturesDto): FloatArray {
        val frameCount = features.frameCount
        if (frameCount <= 0) return FloatArray(0)
        val offset = RMS_CHANNEL_INDEX * frameCount
        if (offset + frameCount > features.soaFeatures.size) return FloatArray(0)
        return features.soaFeatures.copyOfRange(offset, offset + frameCount)
    }

    private fun isNonEmptyRegularNonSymlink(file: File): Boolean {
        return try {
            !java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isFile && file.length() > 0L
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val TAG = "TakeAnalysisUseCase"
        private const val DIRECT_BUFFER_CAPACITY_BYTES = 3_407_872
        private const val DEFAULT_WAVEFORM_WIDTH = 1024
        private const val FRAMES_PER_MS = 48L
        private const val FRAME_MS = 10L
        private const val RMS_CHANNEL_INDEX = 3
        private const val SOURCE_MASK_REF = (1 shl 1) or (1 shl 2)
        private const val SOURCE_MASK_USER = 1 shl 3
    }
}
