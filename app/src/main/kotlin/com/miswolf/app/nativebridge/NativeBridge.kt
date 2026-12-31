package com.miswolf.app.nativebridge

import androidx.annotation.Keep
import java.nio.ByteBuffer

/**
 * Status codes matching DD-1 §4.2 (`mw_status_t`).
 */
typealias MwStatus = com.miswolf.domain.contracts.MwStatus

/**
 * Slot indices for `nativePollRealtimeFrame` float output matching `MwRealtimePitchSlot` in `contracts_v2.h`.
 */
object RealtimePitchSlot {
    const val F0_MIDI: Int = 0
    const val SMOOTHED_F0_MIDI: Int = 1
    const val PITCH_CONFIDENCE: Int = 2
    const val VOICED_FLAG: Int = 3
    const val RMS_DBFS: Int = 4
    const val CLIPPING_FLAG: Int = 5
    const val DISCONTINUITY_FLAG: Int = 6
    const val FLOAT_COUNT: Int = 7
}

/**
 * Direct JNI bridge to `libmiswolf_native.so`.
 *
 * Method signatures match `cpp/audio_engine/src/jni_bridge.cpp` 1:1 (21 native methods).
 */
@Keep
object NativeBridge {
    private const val LIBRARY_NAME: String = "miswolf_native"

    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        ensureLoaded()
    }

    /**
     * Attempts to load `libmiswolf_native.so` safely without crashing JVM unit tests.
     */
    fun ensureLoaded(): Boolean {
        if (isLoaded) return true
        return synchronized(this) {
            if (isLoaded) return@synchronized true
            try {
                System.loadLibrary(LIBRARY_NAME)
                isLoaded = true
                true
            } catch (_: UnsatisfiedLinkError) {
                isLoaded = false
                false
            } catch (_: SecurityException) {
                isLoaded = false
                false
            }
        }
    }

    // -------------------------------------------------------------------------
    // Existing 3 JNI functions (preserved verbatim from M0-02)
    // -------------------------------------------------------------------------

    @JvmStatic
    external fun nativeGetFormatVersion(): Int

    @JvmStatic
    external fun nativeGetDspAlgoVersion(): Int

    @JvmStatic
    external fun nativeVerifyDirectBufferV2(
        directBuf: ByteBuffer,
        length: Int,
        expectedSourceMask: Int,
        verifyCrc32: Boolean,
    ): Int

    // -------------------------------------------------------------------------
    // M1-02: 18 JNI functions (DD-1 §4.3)
    // -------------------------------------------------------------------------

    @JvmStatic
    external fun nativeCreate(sampleRateHint: Int): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeApplyCalibration(
        handle: Long,
        noiseFloorDbfs: Float,
        latencyOffsetSamples: Long,
    ): Int

    @JvmStatic
    external fun nativeRunCalibrationPhase(
        handle: Long,
        phase: Int,
        outMetrics: FloatArray,
    ): Int

    @JvmStatic
    external fun nativeStartMetronomePreview(
        handle: Long,
        bpm: Float,
    ): Int

    @JvmStatic
    external fun nativePollEngineEvent(
        handle: Long,
        outEvent: IntArray,
    ): Int

    @JvmStatic
    external fun nativeStartSolo(
        handle: Long,
        outUserPcmPath: String,
    ): Int

    @JvmStatic
    external fun nativeStartKaraoke(
        handle: Long,
        instPcmPath: String,
        refVocalPcmPath: String,
        outUserPcmPath: String,
        startMediaFrame: Long,
    ): Int

    @JvmStatic
    external fun nativeStopAndFinalize(
        handle: Long,
        outCounts: LongArray,
        outRatios: FloatArray,
    ): Int

    @JvmStatic
    external fun nativeStartCompare(
        handle: Long,
        instPcmPath: String,
        refVocalPcmPath: String,
        userPcmPath: String,
        startMediaFrame: Long,
        userFrameOffset: Long = 0L,
    ): Int

    @JvmStatic
    external fun nativeSetCompareMix(
        handle: Long,
        refWeight: Float,
        userWeight: Float,
        instWeight: Float,
        lrSplit: Boolean,
    ): Int

    @JvmStatic
    external fun nativeSeekMediaFrame(
        handle: Long,
        mediaFrame: Long,
    ): Int

    @JvmStatic
    external fun nativePollRealtimeFrame(
        handle: Long,
        outMediaFrame: LongArray,
        outPitch: FloatArray,
    ): Int

    @JvmStatic
    external fun nativeBuildRefFeaturesBin(
        jobId: Long,
        vocalPcmPath: String,
        sampleFormat: Int,
        sourceType: Int,
        outBinPath: String,
    ): Int

    @JvmStatic
    external fun nativeFinalizeSeparatedStems(
        jobId: Long,
        orig44kPath: String?,
        vocals44kPath: String,
        noVocals44kPath: String?,
        sourceType: Int,
        corrLr: Double,
        outDirPath: String,
        outTotalSamples48k: LongArray,
    ): Int

    @JvmStatic
    external fun nativeCancelJob(jobId: Long)

    @JvmStatic
    external fun nativeGetJobProgress(jobId: Long): Int

    @JvmStatic
    external fun nativeExtractUserTakeFeatures(
        handle: Long,
        jobId: Long,
        userPcmPath: String,
        noiseFloorDbfs: Float,
        agcSuspected: Boolean,
        outDirectBuf: ByteBuffer,
        outWrittenBytes: IntArray,
    ): Int
}

/**
 * Pure-Kotlin abstraction over [NativeBridge] enabling JVM unit tests without native `.so`.
 */
interface AudioEngineGateway {
    fun getFormatVersion(): Int
    fun getDspAlgoVersion(): Int
    fun verifyDirectBufferV2(
        directBuf: ByteBuffer,
        length: Int,
        expectedSourceMask: Int,
        verifyCrc32: Boolean,
    ): Int

    fun create(sampleRateHint: Int): Long
    fun destroy(handle: Long)
    fun applyCalibration(handle: Long, noiseFloorDbfs: Float, latencyOffsetSamples: Long): Int
    fun runCalibrationPhase(handle: Long, phase: Int, outMetrics: FloatArray): Int
    fun startMetronomePreview(handle: Long, bpm: Float): Int
    fun pollEngineEvent(handle: Long, outEvent: IntArray): Int

    fun startSolo(handle: Long, outUserPcmPath: String): Int
    fun startKaraoke(
        handle: Long,
        instPcmPath: String,
        refVocalPcmPath: String,
        outUserPcmPath: String,
        startMediaFrame: Long,
    ): Int
    fun stopAndFinalize(handle: Long, outCounts: LongArray, outRatios: FloatArray): Int

    fun startCompare(
        handle: Long,
        instPcmPath: String,
        refVocalPcmPath: String,
        userPcmPath: String,
        startMediaFrame: Long,
        userFrameOffset: Long = 0L,
    ): Int
    fun setCompareMix(
        handle: Long,
        refWeight: Float,
        userWeight: Float,
        instWeight: Float,
        lrSplit: Boolean,
    ): Int
    fun seekMediaFrame(handle: Long, mediaFrame: Long): Int

    fun pollRealtimeFrame(handle: Long, outMediaFrame: LongArray, outPitch: FloatArray): Int

    fun buildRefFeaturesBin(
        jobId: Long,
        vocalPcmPath: String,
        sampleFormat: Int,
        sourceType: Int,
        outBinPath: String,
    ): Int
    fun finalizeSeparatedStems(
        jobId: Long,
        orig44kPath: String?,
        vocals44kPath: String,
        noVocals44kPath: String?,
        sourceType: Int,
        corrLr: Double,
        outDirPath: String,
        outTotalSamples48k: LongArray,
    ): Int
    fun cancelJob(jobId: Long)
    fun getJobProgress(jobId: Long): Int

    fun extractUserTakeFeatures(
        handle: Long,
        jobId: Long,
        userPcmPath: String,
        noiseFloorDbfs: Float,
        agcSuspected: Boolean,
        outDirectBuf: ByteBuffer,
        outWrittenBytes: IntArray,
    ): Int
}

/**
 * Default [AudioEngineGateway] delegating directly to [NativeBridge].
 */
class NativeAudioEngineGateway : AudioEngineGateway {
    private fun isValidPath(path: String?): Boolean = path == null || '\u0000' !in path

    override fun getFormatVersion(): Int =
        if (NativeBridge.ensureLoaded()) NativeBridge.nativeGetFormatVersion() else 0

    override fun getDspAlgoVersion(): Int =
        if (NativeBridge.ensureLoaded()) NativeBridge.nativeGetDspAlgoVersion() else 0

    override fun verifyDirectBufferV2(
        directBuf: ByteBuffer,
        length: Int,
        expectedSourceMask: Int,
        verifyCrc32: Boolean,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativeVerifyDirectBufferV2(
            directBuf,
            length,
            expectedSourceMask,
            verifyCrc32,
        )
    }

    override fun create(sampleRateHint: Int): Long =
        if (NativeBridge.ensureLoaded()) NativeBridge.nativeCreate(sampleRateHint) else 0L

    override fun destroy(handle: Long) {
        if (NativeBridge.ensureLoaded() && handle > 0L) NativeBridge.nativeDestroy(handle)
    }

    override fun applyCalibration(
        handle: Long,
        noiseFloorDbfs: Float,
        latencyOffsetSamples: Long,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativeApplyCalibration(handle, noiseFloorDbfs, latencyOffsetSamples)
    }

    override fun runCalibrationPhase(handle: Long, phase: Int, outMetrics: FloatArray): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativeRunCalibrationPhase(handle, phase, outMetrics)
    }

    override fun startMetronomePreview(handle: Long, bpm: Float): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativeStartMetronomePreview(handle, bpm)
    }

    override fun pollEngineEvent(handle: Long, outEvent: IntArray): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativePollEngineEvent(handle, outEvent)
    }

    override fun startSolo(handle: Long, outUserPcmPath: String): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        if (!isValidPath(outUserPcmPath)) return MwStatus.ERR_INVALID_ARG
        return NativeBridge.nativeStartSolo(handle, outUserPcmPath)
    }

    override fun startKaraoke(
        handle: Long,
        instPcmPath: String,
        refVocalPcmPath: String,
        outUserPcmPath: String,
        startMediaFrame: Long,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        if (!isValidPath(instPcmPath) || !isValidPath(refVocalPcmPath) || !isValidPath(outUserPcmPath)) {
            return MwStatus.ERR_INVALID_ARG
        }
        return NativeBridge.nativeStartKaraoke(
            handle,
            instPcmPath,
            refVocalPcmPath,
            outUserPcmPath,
            startMediaFrame,
        )
    }

    override fun stopAndFinalize(handle: Long, outCounts: LongArray, outRatios: FloatArray): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativeStopAndFinalize(handle, outCounts, outRatios)
    }

    override fun startCompare(
        handle: Long,
        instPcmPath: String,
        refVocalPcmPath: String,
        userPcmPath: String,
        startMediaFrame: Long,
        userFrameOffset: Long,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        if (!isValidPath(instPcmPath) || !isValidPath(refVocalPcmPath) || !isValidPath(userPcmPath)) {
            return MwStatus.ERR_INVALID_ARG
        }
        return NativeBridge.nativeStartCompare(
            handle,
            instPcmPath,
            refVocalPcmPath,
            userPcmPath,
            startMediaFrame,
            userFrameOffset,
        )
    }

    override fun setCompareMix(
        handle: Long,
        refWeight: Float,
        userWeight: Float,
        instWeight: Float,
        lrSplit: Boolean,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativeSetCompareMix(handle, refWeight, userWeight, instWeight, lrSplit)
    }

    override fun seekMediaFrame(handle: Long, mediaFrame: Long): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativeSeekMediaFrame(handle, mediaFrame)
    }

    override fun pollRealtimeFrame(
        handle: Long,
        outMediaFrame: LongArray,
        outPitch: FloatArray,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        return NativeBridge.nativePollRealtimeFrame(handle, outMediaFrame, outPitch)
    }

    override fun buildRefFeaturesBin(
        jobId: Long,
        vocalPcmPath: String,
        sampleFormat: Int,
        sourceType: Int,
        outBinPath: String,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        if (!isValidPath(vocalPcmPath) || !isValidPath(outBinPath)) return MwStatus.ERR_INVALID_ARG
        return NativeBridge.nativeBuildRefFeaturesBin(
            jobId,
            vocalPcmPath,
            sampleFormat,
            sourceType,
            outBinPath,
        )
    }

    override fun finalizeSeparatedStems(
        jobId: Long,
        orig44kPath: String?,
        vocals44kPath: String,
        noVocals44kPath: String?,
        sourceType: Int,
        corrLr: Double,
        outDirPath: String,
        outTotalSamples48k: LongArray,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        if (!isValidPath(orig44kPath) || !isValidPath(vocals44kPath) || !isValidPath(noVocals44kPath) || !isValidPath(outDirPath)) {
            return MwStatus.ERR_INVALID_ARG
        }
        return NativeBridge.nativeFinalizeSeparatedStems(
            jobId,
            orig44kPath,
            vocals44kPath,
            noVocals44kPath,
            sourceType,
            corrLr,
            outDirPath,
            outTotalSamples48k,
        )
    }

    override fun cancelJob(jobId: Long) {
        if (NativeBridge.ensureLoaded()) NativeBridge.nativeCancelJob(jobId)
    }

    override fun getJobProgress(jobId: Long): Int =
        if (NativeBridge.ensureLoaded()) NativeBridge.nativeGetJobProgress(jobId) else 0

    override fun extractUserTakeFeatures(
        handle: Long,
        jobId: Long,
        userPcmPath: String,
        noiseFloorDbfs: Float,
        agcSuspected: Boolean,
        outDirectBuf: ByteBuffer,
        outWrittenBytes: IntArray,
    ): Int {
        if (!NativeBridge.ensureLoaded()) return MwStatus.ERR_AUDIO_OPEN_FAILED
        if (!isValidPath(userPcmPath)) return MwStatus.ERR_INVALID_ARG
        return NativeBridge.nativeExtractUserTakeFeatures(
            handle,
            jobId,
            userPcmPath,
            noiseFloorDbfs,
            agcSuspected,
            outDirectBuf,
            outWrittenBytes,
        )
    }
}
