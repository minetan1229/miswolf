package com.miswolf.app.e2e

import androidx.lifecycle.SavedStateHandle
import com.miswolf.app.diagnosis.DiagnosisAnalysisPipeline
import com.miswolf.app.diagnosis.PendingTakeAnalysisStore
import com.miswolf.app.diagnosis.PendingTakeCapture
import com.miswolf.app.diagnosis.TakeAnalysisOutcome
import com.miswolf.app.diagnosis.TakeAnalysisUseCase
import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.app.nativebridge.RealtimePitchSlot
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.SingUiEvent
import com.miswolf.app.ui.viewmodel.SingViewModel
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.RefFeaturesBinaryParser
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SoloRecordingToDiagnosisE2eTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test(timeout = 10_000L)
    fun pollRealtimeFrameHonorsRcSemanticsAndPitchSlotMapping() = runTest(testDispatcher) {
        var pollReturnCode = 0
        val fakeGateway = createFakeGateway(
            onPollRealtimeFrame = { outMediaFrame, outPitch ->
                if (pollReturnCode == 1) {
                    outMediaFrame[0] = 4_800L
                    outMediaFrame[1] = 10L
                    outPitch[RealtimePitchSlot.F0_MIDI] = 60.0f
                    outPitch[RealtimePitchSlot.SMOOTHED_F0_MIDI] = 69.0f
                    outPitch[RealtimePitchSlot.PITCH_CONFIDENCE] = 0.92f
                    outPitch[RealtimePitchSlot.VOICED_FLAG] = 1.0f
                    outPitch[RealtimePitchSlot.RMS_DBFS] = -18.0f
                    outPitch[RealtimePitchSlot.CLIPPING_FLAG] = 0.0f
                    outPitch[RealtimePitchSlot.DISCONTINUITY_FLAG] = 0.0f
                }
                pollReturnCode
            },
        )

        val pendingStore = PendingTakeAnalysisStore()
        val vm = SingViewModel(
            savedStateHandle = SavedStateHandle(mapOf(SingViewModel.KEY_MODE to SingMode.SOLO.name)),
            gateway = fakeGateway,
            pendingTakeStore = pendingStore,
            controlDispatcher = testDispatcher,
        )

        // Avoid spawning the infinite 75ms background event polling loop inside runTest's scheduler.
        vm.setUiStarted(false)
        vm.onEvent(SingUiEvent.ToggleRecording)
        runCurrent()
        assertTrue(vm.uiState.value.isRecording)

        pollReturnCode = 0
        vm.pollRealtimeFrame()
        assertEquals(0L, vm.frameState.latestDisplayFrame)

        pollReturnCode = 1
        vm.pollRealtimeFrame()
        assertEquals(SingCanvasFrameState.computeDisplayFrame(4_800L, 0L), vm.frameState.latestDisplayFrame)

        vm.onEvent(SingUiEvent.ToggleRecording)
        runCurrent()
        assertFalse(vm.uiState.value.isRecording)
        val takeId = vm.savedStateTakeIdForTest()
        val captured = pendingStore.peek(takeId)
        assertNotNull(captured)
        assertEquals(6_000L, captured!!.voicedDurationMs)
    }

    @Test
    fun soloTakeEndToEndParsesUserFeaturesWithZeroCrcTrailerAndPersistsSummary() {
        val tempDir = Files.createTempDirectory("miswolf_e2e_crc_").toFile()
        try {
            val layout = MiswolfStorageLayout(tempDir)
            val takeId = "solo_e2e_take_001"
            val userPcmFile = File(tempDir, "user.pcm").apply {
                writeBytes(ByteArray(48_000 * 2 * 4))
            }
            val userBinaryWithZeroCrc = buildValidUserTakeBinaryV2WithZeroCrc(frameCount = 400)

            val fakeGateway = createFakeGateway(
                onExtractUserTakeFeatures = { outDirectBuf, outWrittenBytes ->
                    outDirectBuf.clear()
                    outDirectBuf.put(userBinaryWithZeroCrc)
                    outWrittenBytes[0] = userBinaryWithZeroCrc.size
                    MwStatus.OK
                },
            )

            val pendingStore = PendingTakeAnalysisStore()
            pendingStore.put(
                PendingTakeCapture(
                    takeId = takeId,
                    mode = SingMode.SOLO,
                    songId = null,
                    userPcmPath = userPcmFile.absolutePath,
                    takeStartMediaFrame = 0L,
                    recordedSamples = 400L * 480L,
                    discontinuitySamples = 0L,
                    nonFiniteCount = 0L,
                    voicedDurationMs = 4_000L,
                    rawClipRatio = 0.0f,
                    clipRatioVoiced = 0.0f,
                    agcSuspected = false,
                    hpfSuspected = false,
                    noiseFloorDbfs = -58.0f,
                    floorClampRatio = 0.0f,
                    isBtMic = false,
                ),
            )

            val summaryRepo = TakeSummaryRepository(layout)
            val useCase = TakeAnalysisUseCase(
                gateway = fakeGateway,
                layout = layout,
                pipeline = DiagnosisAnalysisPipeline(),
                summaryRepository = summaryRepo,
                pendingStore = pendingStore,
            )

            val outcome = useCase.analyzePendingTake(
                takeId = takeId,
                mode = SingMode.SOLO,
                songId = null,
                engineHandle = 42L,
            )

            assertTrue("Expected Success, got $outcome", outcome is TakeAnalysisOutcome.Success)
            val success = outcome as TakeAnalysisOutcome.Success
            assertEquals(takeId, success.result.summary.takeId)
            assertTrue(layout.soloTakeSummaryFile(takeId).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun buildValidUserTakeBinaryV2WithZeroCrc(frameCount: Int): ByteArray {
        val soaBytes = frameCount * RefFeaturesBinaryParser.NUM_CHANNELS * 4
        val flagsBytes = (frameCount + 3) and 3.inv()
        val payloadBytes = soaBytes + flagsBytes
        val totalBytes = RefFeaturesBinaryParser.HEADER_SIZE + payloadBytes + 4

        val buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('M'.code.toByte()).put('W'.code.toByte()).put('R'.code.toByte()).put('F'.code.toByte())
        buf.putShort(RefFeaturesBinaryParser.FORMAT_VERSION_V2.toShort())
        buf.putShort(RefFeaturesBinaryParser.HEADER_SIZE.toShort())
        buf.putInt(RefFeaturesBinaryParser.DSP_ALGO_VERSION_CURRENT.toInt())
        buf.putInt(RefFeaturesBinaryParser.SAMPLE_RATE_HZ.toInt())
        buf.putShort(RefFeaturesBinaryParser.FRAME_SIZE.toShort())
        buf.putShort(RefFeaturesBinaryParser.HOP_SAMPLES.toShort())
        buf.putShort(RefFeaturesBinaryParser.WINDOW_CENTER_OFFSET.toShort())
        buf.putShort(RefFeaturesBinaryParser.NUM_CHANNELS.toShort())
        buf.put(RefFeaturesBinaryParser.LAYOUT_CHANNEL_MAJOR_SOA_F32_LE.toByte())
        buf.put(3.toByte()) // source_type = user_take
        buf.putShort(0) // reserved0
        buf.putInt(frameCount)
        buf.putInt(0) // global_valid_flags
        buf.putFloat(0.0f) // tuning_offset_cent (must be 0.0f for user_take)

        val off0 = RefFeaturesBinaryParser.HEADER_SIZE
        val off1 = off0 + soaBytes
        val off2 = off1 + flagsBytes
        // sec0: soa_features
        buf.putInt(off0).putInt(frameCount * RefFeaturesBinaryParser.NUM_CHANNELS).putInt(4)
        // sec1: frame_flags
        buf.putInt(off1).putInt(frameCount).putInt(1)
        // sec2..5: empty
        buf.putInt(off2).putInt(0).putInt(8)
        buf.putInt(off2).putInt(0).putInt(20)
        buf.putInt(off2).putInt(0).putInt(20)
        buf.putInt(off2).putInt(0).putInt(16)

        buf.putInt(payloadBytes)
        buf.putInt(frameCount * RefFeaturesBinaryParser.HOP_SAMPLES)
        buf.putInt(0).putInt(0) // reserved1

        // SoA channels (all frames voiced and clean)
        val chValues = floatArrayOf(
            60.0f,  // ch0: f0_midi
            0.95f,  // ch1: pitch_conf
            1.0f,   // ch2: voiced_mask
            -18.0f, // ch3: rms_dbfs
            14.0f,  // ch4: hnr_db
            12.0f,  // ch5: cpp_db
            10.0f,  // ch6: spectral_flux
            -6.0f,  // ch7: spectral_tilt
            1200.0f,// ch8: spectral_centroid_hz
            0.0f,   // ch9: h1_h2_db (FLAG_H1_H2_VALID unset -> 0.0f)
            0.0f,   // ch10: jitter_pct (FLAG_JITTER_SHIMMER_VALID unset -> 0.0f)
            0.0f,   // ch11: shimmer_pct
        )
        for (ch in 0 until RefFeaturesBinaryParser.NUM_CHANNELS) {
            val v = chValues[ch]
            for (f in 0 until frameCount) {
                buf.putFloat(v)
            }
        }

        // frame_flags + zero padding
        for (f in 0 until frameCount) {
            buf.put(MwFrameFlags.FLAG_VOICED.toByte())
        }
        for (pad in frameCount until flagsBytes) {
            buf.put(0.toByte())
        }

        // Trailing CRC32 = 0u (matches C++ RefFeaturesSerializer::write_v2(..., include_crc32 = false))
        buf.putInt(0)
        return buf.array()
    }

    private fun createFakeGateway(
        onPollRealtimeFrame: (LongArray, FloatArray) -> Int = { _, _ -> 0 },
        onExtractUserTakeFeatures: (ByteBuffer, IntArray) -> Int = { _, _ -> MwStatus.OK },
    ): AudioEngineGateway = object : AudioEngineGateway {
        override fun getFormatVersion(): Int = 2
        override fun getDspAlgoVersion(): Int = 1
        override fun verifyDirectBufferV2(
            directBuf: ByteBuffer,
            length: Int,
            expectedSourceMask: Int,
            verifyCrc32: Boolean,
        ): Int = MwStatus.OK

        override fun create(sampleRateHint: Int): Long = 42L
        override fun destroy(handle: Long) = Unit
        override fun applyCalibration(handle: Long, noiseFloorDbfs: Float, latencyOffsetSamples: Long): Int = MwStatus.OK
        override fun runCalibrationPhase(handle: Long, phase: Int, outMetrics: FloatArray): Int = MwStatus.OK
        override fun startMetronomePreview(handle: Long, bpm: Float): Int = MwStatus.OK
        override fun pollEngineEvent(handle: Long, outEvent: IntArray): Int = 0
        override fun startSolo(handle: Long, outUserPcmPath: String): Int = MwStatus.OK
        override fun startKaraoke(
            handle: Long,
            instPcmPath: String,
            refVocalPcmPath: String,
            outUserPcmPath: String,
            startMediaFrame: Long,
        ): Int = MwStatus.OK

        override fun stopAndFinalize(handle: Long, outCounts: LongArray, outRatios: FloatArray): Int {
            outCounts[0] = 48_000L * 8L
            outCounts[1] = 0L
            outCounts[2] = 0L
            outCounts[3] = 6_000L
            outRatios[0] = 0.0f
            outRatios[1] = 0.0f
            outRatios[2] = 0.0f
            outRatios[3] = 0.0f
            outRatios[4] = -58.0f
            outRatios[5] = 0.0f
            return MwStatus.OK
        }

        override fun startCompare(
            handle: Long,
            instPcmPath: String,
            refVocalPcmPath: String,
            userPcmPath: String,
            startMediaFrame: Long,
            userFrameOffset: Long,
        ): Int = MwStatus.OK

        override fun setCompareMix(
            handle: Long,
            refWeight: Float,
            userWeight: Float,
            instWeight: Float,
            lrSplit: Boolean,
        ): Int = MwStatus.OK

        override fun seekMediaFrame(handle: Long, mediaFrame: Long): Int = MwStatus.OK
        override fun pollRealtimeFrame(
            handle: Long,
            outMediaFrame: LongArray,
            outPitch: FloatArray,
        ): Int = onPollRealtimeFrame(outMediaFrame, outPitch)

        override fun buildRefFeaturesBin(
            jobId: Long,
            vocalPcmPath: String,
            sampleFormat: Int,
            sourceType: Int,
            outBinPath: String,
        ): Int = MwStatus.OK

        override fun finalizeSeparatedStems(
            jobId: Long,
            orig44kPath: String?,
            vocals44kPath: String,
            noVocals44kPath: String?,
            sourceType: Int,
            corrLr: Double,
            outDirPath: String,
            outTotalSamples48k: LongArray,
        ): Int = MwStatus.OK

        override fun cancelJob(jobId: Long) = Unit
        override fun getJobProgress(jobId: Long): Int = 0
        override fun extractUserTakeFeatures(
            handle: Long,
            jobId: Long,
            userPcmPath: String,
            noiseFloorDbfs: Float,
            agcSuspected: Boolean,
            outDirectBuf: ByteBuffer,
            outWrittenBytes: IntArray,
        ): Int = onExtractUserTakeFeatures(outDirectBuf, outWrittenBytes)
    }
}

private fun SingViewModel.savedStateTakeIdForTest(): String {
    val field = SingViewModel::class.java.getDeclaredField("activeTakeId")
    field.isAccessible = true
    return field.get(this) as String
}
