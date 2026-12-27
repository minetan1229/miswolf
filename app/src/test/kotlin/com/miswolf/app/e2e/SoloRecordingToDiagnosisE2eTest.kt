package com.miswolf.app.e2e

import androidx.lifecycle.SavedStateHandle
import com.miswolf.app.diagnosis.PendingTakeAnalysisStore
import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.app.nativebridge.RealtimePitchSlot
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.SingUiEvent
import com.miswolf.app.ui.viewmodel.SingViewModel
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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

    @Test
    fun pollRealtimeFrameHonorsRcSemanticsAndPitchSlotMapping() = runTest(testDispatcher) {
        var pollReturnCode = 0
        val fakeGateway = object : AudioEngineGateway {
            override fun getFormatVersion(): Int = 2
            override fun getDspAlgoVersion(): Int = 200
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
            ): Int {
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
                return pollReturnCode
            }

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
            ): Int = MwStatus.OK
        }

        val pendingStore = PendingTakeAnalysisStore()
        val vm = SingViewModel(
            savedStateHandle = SavedStateHandle(mapOf(SingViewModel.KEY_MODE to SingMode.SOLO.name)),
            gateway = fakeGateway,
            pendingTakeStore = pendingStore,
            controlDispatcher = testDispatcher,
        )

        vm.onEvent(SingUiEvent.ToggleRecording)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isRecording)

        pollReturnCode = 0
        vm.pollRealtimeFrame()
        assertEquals(0L, vm.frameState.latestDisplayFrame)

        pollReturnCode = 1
        vm.pollRealtimeFrame()
        assertEquals(4_800L, vm.frameState.latestDisplayFrame)

        vm.onEvent(SingUiEvent.ToggleRecording)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isRecording)
        val takeId = vm.savedStateTakeIdForTest()
        val captured = pendingStore.peek(takeId)
        assertNotNull(captured)
        assertEquals(6_000L, captured!!.voicedDurationMs)
    }
}

private fun SingViewModel.savedStateTakeIdForTest(): String {
    val field = SingViewModel::class.java.getDeclaredField("activeTakeId")
    field.isAccessible = true
    return field.get(this) as String
}
