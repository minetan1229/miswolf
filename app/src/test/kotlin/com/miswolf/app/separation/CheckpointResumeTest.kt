package com.miswolf.app.separation

import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.domain.contracts.ModelLicense
import com.miswolf.domain.contracts.ModelManifestDto
import com.miswolf.domain.contracts.SeparationCheckpointDto
import com.miswolf.separation.DeviceMemoryInfo
import com.miswolf.separation.DeviceMemoryProvider
import com.miswolf.separation.InferenceSession
import com.miswolf.separation.InferenceSessionFactory
import com.miswolf.separation.OrtSessionConfig
import com.miswolf.separation.OrtSessionHolder
import com.miswolf.separation.TensorSpec
import com.miswolf.separation.TukeyOlaMath
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sin

class CheckpointResumeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun umxhqPauseCorruptTailTruncateAndResumeMatchesUninterrupted() = runBlocking {
        verifyPauseTruncateResumeMatches(sourceType = 1, modelId = "umxhq_test")
    }

    @Test
    fun htdemucsPauseCorruptTailTruncateAndResumeMatchesUninterrupted() = runBlocking {
        verifyPauseTruncateResumeMatches(sourceType = 2, modelId = "htdemucs_test")
    }

    @Test
    fun resumeFromFinalizingSkipsOrtSessionCreationAndCallsFinalizeOnly() = runBlocking {
        val manifest = createManifest(sourceType = 2, modelId = "htdemucs_fin")
        val root = tempFolder.newFolder("finalizing_resume")
        val stagingDir = File(root, "staging").apply { mkdirs() }
        val songsDir = File(root, "songs").apply { mkdirs() }

        val chunkSamples = manifest.chunkSamples
        val overlapSamples = manifest.overlapSamples
        val hopSamples = TukeyOlaMath.computeHop(chunkSamples, overlapSamples)
        val totalFrames44k = hopSamples.toLong() * 3L + overlapSamples.toLong()
        val totalChunks = TukeyOlaMath.computeTotalChunks(totalFrames44k, chunkSamples, overlapSamples)

        // Create exact-sized .f32 stem files matching totalFrames44k stereo float32 frames (8 bytes/frame).
        val vocalsBytes = ByteArray((totalFrames44k * 8L).toInt())
        val noVocalsBytes = ByteArray((totalFrames44k * 8L).toInt())
        File(stagingDir, SeparationCheckpointStore.VOCALS_FILE).writeBytes(vocalsBytes)
        File(stagingDir, SeparationCheckpointStore.NO_VOCALS_FILE).writeBytes(noVocalsBytes)

        val cp = SeparationCheckpointDto(
            schemaVersion = SeparationCheckpointStore.CHECKPOINT_SCHEMA_VERSION,
            jobId = "job_fin_1",
            stage = SeparationCheckpointStore.STAGE_FINALIZING,
            songId = null,
            modelId = manifest.modelId,
            modelSha256 = manifest.sha256,
            sourceType = manifest.sourceType,
            inputSha256 = TEST_INPUT_SHA256,
            totalFrames44k = totalFrames44k,
            chunkSamples = chunkSamples,
            overlapSamples = overlapSamples,
            completedChunks = totalChunks,
            totalChunks = totalChunks,
            writtenFrames44k = totalFrames44k,
            vocalsTailFile = SeparationCheckpointStore.VOCALS_TAIL_FILE,
            noVocalsTailFile = SeparationCheckpointStore.NO_VOCALS_TAIL_FILE,
        )
        SeparationCheckpointStore().saveCheckpointAtomic(
            stagingDir = stagingDir,
            checkpoint = cp,
            vocalsTailBytes = null,
            noVocalsTailBytes = null,
        )

        val ortFactoryCalls = AtomicInteger(0)
        val finalizeCalls = AtomicInteger(0)
        val engine = RecordingAudioEngineGateway(onFinalize = { _, outDir, outTotal ->
            finalizeCalls.incrementAndGet()
            File(outDir, "inst.pcm").writeBytes(byteArrayOf(1, 2, 3, 4))
            outTotal[0] = totalFrames44k * 48_000L / 44_100L
            MwStatus.OK
        })

        val orchestrator = SeparationOrchestrator(
            audioEngine = engine,
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = {
                ortFactoryCalls.incrementAndGet()
                throw AssertionError("OrtSessionFactory must not be called when resuming from finalizing")
            },
        )

        val outcome = orchestrator.run(
            request = SeparationRequest(
                jobId = 42L,
                jobKey = "job_fin_1",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = {
                throw AssertionError("Audio source must not be opened when resuming from finalizing")
            },
        )

        assertTrue("Expected Completed outcome, got $outcome", outcome is SeparationOutcome.Completed)
        assertEquals(0, ortFactoryCalls.get())
        assertEquals(1, finalizeCalls.get())
    }

    @Test
    fun timeoutPauseDoesNotWriteAdditionalCheckpointAndPreservesLastCommitted() = runBlocking {
        val manifest = createManifest(sourceType = 1, modelId = "umxhq_timeout")
        val root = tempFolder.newFolder("timeout_case")
        val stagingDir = File(root, "staging").apply { mkdirs() }
        val songsDir = File(root, "songs").apply { mkdirs() }
        val hop = TukeyOlaMath.computeHop(manifest.chunkSamples, manifest.overlapSamples)
        // 10 chunks -> periodic checkpoint saves at chunk 5 (completedChunks == 5).
        val totalFrames = hop.toLong() * 9L + manifest.chunkSamples.toLong()
        val inputPcm = generateStereoSignal(totalFrames.toInt())

        val chunksCompleted = AtomicInteger(0)
        val pauseFlag = AtomicBoolean(false)
        val terminateCalled = AtomicBoolean(false)
        var snapshotJsonAfterChunk5: String? = null
        var snapshotTailAfterChunk5: ByteArray? = null

        val checkpointFile = File(stagingDir, SeparationCheckpointStore.CHECKPOINT_FILE)
        val tailFile = File(stagingDir, SeparationCheckpointStore.VOCALS_TAIL_FILE)

        val orchestrator = SeparationOrchestrator(
            audioEngine = RecordingAudioEngineGateway(),
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = { m ->
                createFakeOrtHolder(m, terminateCalled)
            },
            pauseController = object : SeparationPauseController {
                override fun pauseReasonOrNull(): PauseReason? =
                    if (pauseFlag.get()) PauseReason.TIMEOUT else null
            },
            onProgress = { completed, _ ->
                chunksCompleted.set(completed)
                if (completed == 6 && checkpointFile.isFile) {
                    snapshotJsonAfterChunk5 = checkpointFile.readText(Charsets.UTF_8)
                    snapshotTailAfterChunk5 = tailFile.readBytes()
                }
                if (completed == 7) {
                    // Trigger TIMEOUT before chunk 8; chunks 6 and 7 are unsaved and must NOT be checkpointed.
                    pauseFlag.set(true)
                }
            },
        )

        val outcome = orchestrator.run(
            request = SeparationRequest(
                jobId = 99L,
                jobKey = "job_timeout",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = { ArrayAudioPcm44kSource(inputPcm, totalFrames / 44_100.0, TEST_INPUT_SHA256) },
        )

        assertTrue("Expected Paused(TIMEOUT), got $outcome", outcome is SeparationOutcome.Paused)
        val paused = outcome as SeparationOutcome.Paused
        assertEquals(PauseReason.TIMEOUT, paused.reason)
        assertTrue("requestTerminate() should be invoked on TIMEOUT", terminateCalled.get())

        // Verify periodic save occurred at chunk 5, and TIMEOUT did not advance checkpoint to chunk 7.
        val cp = paused.checkpoint
        assertNotNull("Expected last committed checkpoint at chunk 5", cp)
        assertEquals(5, cp!!.completedChunks)
        assertTrue(checkpointFile.isFile)
        val jsonAfterTimeout = checkpointFile.readText(Charsets.UTF_8)
        assertTrue(jsonAfterTimeout.contains("\"completed_chunks\":5"))
        assertFalse(jsonAfterTimeout.contains("\"completed_chunks\":7"))
        assertNotNull("Expected snapshot JSON captured after chunk 5", snapshotJsonAfterChunk5)
        assertNotNull("Expected snapshot OLA tail captured after chunk 5", snapshotTailAfterChunk5)
        assertEquals(snapshotJsonAfterChunk5, jsonAfterTimeout)
        assertTrue(snapshotTailAfterChunk5!!.contentEquals(tailFile.readBytes()))
    }

    @Test
    fun timeoutBeforeAnyCheckpointCreatesNoCheckpointFile() = runBlocking {
        val manifest = createManifest(sourceType = 1, modelId = "umxhq_timeout_early")
        val root = tempFolder.newFolder("timeout_early")
        val stagingDir = File(root, "staging").apply { mkdirs() }
        val songsDir = File(root, "songs").apply { mkdirs() }
        val hop = TukeyOlaMath.computeHop(manifest.chunkSamples, manifest.overlapSamples)
        val totalFrames = hop.toLong() * 3L + manifest.chunkSamples.toLong()
        val inputPcm = generateStereoSignal(totalFrames.toInt())

        val pauseFlag = AtomicBoolean(false)
        val orchestrator = SeparationOrchestrator(
            audioEngine = RecordingAudioEngineGateway(),
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = { createFakeOrtHolder(it) },
            pauseController = object : SeparationPauseController {
                override fun pauseReasonOrNull(): PauseReason? =
                    if (pauseFlag.get()) PauseReason.TIMEOUT else null
            },
            onProgress = { completed, _ ->
                if (completed == 2) pauseFlag.set(true)
            },
        )

        val outcome = orchestrator.run(
            request = SeparationRequest(
                jobId = 100L,
                jobKey = "job_timeout_early",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = { ArrayAudioPcm44kSource(inputPcm, totalFrames / 44_100.0, TEST_INPUT_SHA256) },
        )

        assertTrue(outcome is SeparationOutcome.Paused)
        val paused = outcome as SeparationOutcome.Paused
        assertEquals(PauseReason.TIMEOUT, paused.reason)
        assertNull(paused.checkpoint)
        assertFalse(File(stagingDir, SeparationCheckpointStore.CHECKPOINT_FILE).exists())
    }

    @Test
    fun songLongerThan600SecondsIsRejectedWithErrSongTooLong() = runBlocking {
        val manifest = createManifest(sourceType = 1, modelId = "umxhq_long")
        val root = tempFolder.newFolder("too_long")
        val stagingDir = File(root, "staging").apply { mkdirs() }
        val songsDir = File(root, "songs").apply { mkdirs() }

        val orchestrator = SeparationOrchestrator(
            audioEngine = RecordingAudioEngineGateway(),
            storageProvider = { 100L * 1024L * 1024L * 1024L },
            sessionHolderFactory = {
                throw AssertionError("ORT session must not open for songs > 600s")
            },
        )

        val outcomeByEst = orchestrator.run(
            request = SeparationRequest(
                jobId = 1L,
                jobKey = "job_long_est",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = {
                ArrayAudioPcm44kSource(
                    interleaved = FloatArray(16),
                    estimatedDurationSeconds = 600.1,
                    inputSha256 = TEST_INPUT_SHA256,
                )
            },
        )
        assertTrue(outcomeByEst is SeparationOutcome.Failed)
        assertEquals(MwStatus.ERR_SONG_TOO_LONG, (outcomeByEst as SeparationOutcome.Failed).statusCode)

        val outcomeByFrames = orchestrator.run(
            request = SeparationRequest(
                jobId = 2L,
                jobKey = "job_long_frames",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = {
                object : AudioPcm44kSource {
                    override val estimatedDurationSeconds: Double = 600.0
                    override val inputSha256: String = TEST_INPUT_SHA256
                    override val knownTotalFrames44k: Long = 600L * 44_100L + 1L
                    override fun skipFrames(frames: Long) {}
                    override fun readFrames(outInterleaved: FloatArray, maxFrames: Int): Int = 0
                    override fun close() {}
                }
            },
        )
        assertTrue(outcomeByFrames is SeparationOutcome.Failed)
        assertEquals(MwStatus.ERR_SONG_TOO_LONG, (outcomeByFrames as SeparationOutcome.Failed).statusCode)
    }

    @Test
    fun insufficientStorageIsRejectedWithErrIoOrErrDiskFull() = runBlocking {
        val manifest = createManifest(sourceType = 2, modelId = "htdemucs_disk")
        val root = tempFolder.newFolder("disk_full")
        val stagingDir = File(root, "staging").apply { mkdirs() }
        val songsDir = File(root, "songs").apply { mkdirs() }
        val estimatedSeconds = 180.0
        val required = SeparationOrchestrator.computeRequiredStorageBytes(manifest.sourceType, estimatedSeconds)

        val orchestrator = SeparationOrchestrator(
            audioEngine = RecordingAudioEngineGateway(),
            storageProvider = { required - 1L },
            sessionHolderFactory = {
                throw AssertionError("ORT session must not open when storage is insufficient")
            },
        )

        val outcome = orchestrator.run(
            request = SeparationRequest(
                jobId = 3L,
                jobKey = "job_disk_full",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = {
                ArrayAudioPcm44kSource(
                    interleaved = FloatArray(16),
                    estimatedDurationSeconds = estimatedSeconds,
                    inputSha256 = TEST_INPUT_SHA256,
                )
            },
        )

        assertTrue("Expected Failed outcome, got $outcome", outcome is SeparationOutcome.Failed)
        val statusCode = (outcome as SeparationOutcome.Failed).statusCode
        assertTrue(
            "Expected ERR_IO_FAILED (${MwStatus.ERR_IO_FAILED}) or ERR_DISK_FULL (${MwStatus.ERR_DISK_FULL}), got $statusCode",
            statusCode == MwStatus.ERR_IO_FAILED || statusCode == MwStatus.ERR_DISK_FULL,
        )
    }

    private suspend fun verifyPauseTruncateResumeMatches(sourceType: Int, modelId: String) {
        val manifest = createManifest(sourceType = sourceType, modelId = modelId)
        val hop = TukeyOlaMath.computeHop(manifest.chunkSamples, manifest.overlapSamples)
        val totalFrames = hop * 6 + 37 // Intentionally non-aligned tail length.
        val inputPcm = generateStereoSignal(totalFrames)
        val estimatedSec = totalFrames / 44_100.0

        // 1. Uninterrupted reference run.
        val refRoot = tempFolder.newFolder("${modelId}_ref")
        val refStaging = File(refRoot, "staging")
        val refSongs = File(refRoot, "songs")
        var refCorr = 0.0
        val refEngine = RecordingAudioEngineGateway(onFinalize = { corrLr, outDir, outTotal ->
            refCorr = corrLr
            File(outDir, "inst.pcm").writeBytes(byteArrayOf(0))
            outTotal[0] = totalFrames.toLong() * 48_000L / 44_100L
            MwStatus.OK
        })
        val refOrchestrator = SeparationOrchestrator(
            audioEngine = refEngine,
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = { createFakeOrtHolder(it) },
        )
        val refOutcome = refOrchestrator.run(
            request = SeparationRequest(
                jobId = 10L,
                jobKey = "job_ref_$modelId",
                stagingDir = refStaging,
                songsRootDir = refSongs,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = { ArrayAudioPcm44kSource(inputPcm, estimatedSec, TEST_INPUT_SHA256) },
        )
        assertTrue("Reference run failed: $refOutcome", refOutcome is SeparationOutcome.Completed)
        val refVocals = readLittleEndianFloats(File(refStaging, SeparationCheckpointStore.VOCALS_FILE))
        val secondaryFileName = if (sourceType == 1) {
            SeparationCheckpointStore.ORIG_FILE
        } else {
            SeparationCheckpointStore.NO_VOCALS_FILE
        }
        val refSecondary = readLittleEndianFloats(File(refStaging, secondaryFileName))

        // 2. Interrupted run paused after chunk 3.
        val resRoot = tempFolder.newFolder("${modelId}_res")
        val resStaging = File(resRoot, "staging")
        val resSongs = File(resRoot, "songs")
        val pauseFlag = AtomicBoolean(false)
        val pauseOrchestrator = SeparationOrchestrator(
            audioEngine = RecordingAudioEngineGateway(),
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = { createFakeOrtHolder(it) },
            pauseController = object : SeparationPauseController {
                override fun pauseReasonOrNull(): PauseReason? =
                    if (pauseFlag.get()) PauseReason.USER_PAUSE else null
            },
            onProgress = { completed, _ ->
                if (completed == 3) {
                    pauseFlag.set(true)
                }
            },
        )
        val pausedOutcome = pauseOrchestrator.run(
            request = SeparationRequest(
                jobId = 11L,
                jobKey = "job_res_$modelId",
                stagingDir = resStaging,
                songsRootDir = resSongs,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = { ArrayAudioPcm44kSource(inputPcm, estimatedSec, TEST_INPUT_SHA256) },
        )
        assertTrue("Expected Paused outcome, got $pausedOutcome", pausedOutcome is SeparationOutcome.Paused)
        assertEquals(3, (pausedOutcome as SeparationOutcome.Paused).checkpoint?.completedChunks)

        // Append trailing garbage bytes to both .f32 files to simulate a partial mid-chunk crash write.
        val garbageBytes = byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F, 0x12, 0x34, 0x56, 0x78, 0x7E)
        appendBytes(File(resStaging, SeparationCheckpointStore.VOCALS_FILE), garbageBytes)
        appendBytes(File(resStaging, secondaryFileName), garbageBytes)

        // 3. Resume from checkpoint; store must truncate garbage and restore exact OLA tails.
        var resCorr = 0.0
        val resEngine = RecordingAudioEngineGateway(onFinalize = { corrLr, outDir, outTotal ->
            resCorr = corrLr
            File(outDir, "inst.pcm").writeBytes(byteArrayOf(0))
            outTotal[0] = totalFrames.toLong() * 48_000L / 44_100L
            MwStatus.OK
        })
        val resumeOrchestrator = SeparationOrchestrator(
            audioEngine = resEngine,
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = { createFakeOrtHolder(it) },
        )
        val resOutcome = resumeOrchestrator.run(
            request = SeparationRequest(
                jobId = 12L,
                jobKey = "job_res_$modelId",
                stagingDir = resStaging,
                songsRootDir = resSongs,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = { ArrayAudioPcm44kSource(inputPcm, estimatedSec, TEST_INPUT_SHA256) },
        )
        assertTrue("Resumed run failed: $resOutcome", resOutcome is SeparationOutcome.Completed)

        val resVocals = readLittleEndianFloats(File(resStaging, SeparationCheckpointStore.VOCALS_FILE))
        val resSecondary = readLittleEndianFloats(File(resStaging, secondaryFileName))

        assertEquals(refVocals.size, resVocals.size)
        for (i in refVocals.indices) {
            assertTrue(
                "Vocals sample mismatch at $i: ref=${refVocals[i]}, res=${resVocals[i]}",
                abs(refVocals[i] - resVocals[i]) < 1e-6f,
            )
        }
        assertEquals(refSecondary.size, resSecondary.size)
        for (i in refSecondary.indices) {
            assertTrue(
                "Secondary stem sample mismatch at $i: ref=${refSecondary[i]}, res=${resSecondary[i]}",
                abs(refSecondary[i] - resSecondary[i]) < 1e-6f,
            )
        }
        assertTrue(
            "Correlation mismatch: ref=$refCorr, res=$resCorr",
            abs(refCorr - resCorr) < 1e-6,
        )
    }

    @Test
    fun streamingUnknownLengthMultiChunkPausesCheckpointsAndResumesCleanly() = runBlocking {
        val manifest = createManifest(sourceType = 1, modelId = "umxhq_stream")
        val root = tempFolder.newFolder("streaming_resume")
        val stagingDir = File(root, "staging").apply { mkdirs() }
        val songsDir = File(root, "songs").apply { mkdirs() }
        val hop = TukeyOlaMath.computeHop(manifest.chunkSamples, manifest.overlapSamples)
        // 8 chunks with unknown total frames (knownTotalFrames44k == null).
        val totalFrames = hop.toLong() * 7L + manifest.chunkSamples.toLong()
        val inputPcm = generateStereoSignal(totalFrames.toInt())
        val estimatedSec = totalFrames / 44_100.0

        val pauseFlag = AtomicBoolean(false)
        val pausedOrchestrator = SeparationOrchestrator(
            audioEngine = RecordingAudioEngineGateway(),
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = { createFakeOrtHolder(it) },
            pauseController = object : SeparationPauseController {
                override fun pauseReasonOrNull(): PauseReason? =
                    if (pauseFlag.get()) PauseReason.USER_PAUSE else null
            },
            onProgress = { completed, _ ->
                if (completed == 5) {
                    pauseFlag.set(true)
                }
            },
        )

        val pausedOutcome = pausedOrchestrator.run(
            request = SeparationRequest(
                jobId = 201L,
                jobKey = "job_stream_pause",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = {
                ArrayAudioPcm44kSource(
                    interleaved = inputPcm,
                    estimatedDurationSeconds = estimatedSec,
                    inputSha256 = TEST_INPUT_SHA256,
                    exposeKnownTotalFrames = false,
                )
            },
        )
        assertTrue("Expected Paused outcome, got $pausedOutcome", pausedOutcome is SeparationOutcome.Paused)
        val pausedCp = (pausedOutcome as SeparationOutcome.Paused).checkpoint
        assertNotNull("Streaming pause must save checkpoint", pausedCp)
        assertEquals(-1L, pausedCp!!.totalFrames44k)
        assertEquals(-1, pausedCp.totalChunks)
        assertEquals(5, pausedCp.completedChunks)

        val resumeOrchestrator = SeparationOrchestrator(
            audioEngine = RecordingAudioEngineGateway(),
            storageProvider = { 10L * 1024L * 1024L * 1024L },
            sessionHolderFactory = { createFakeOrtHolder(it) },
        )
        val resumedOutcome = resumeOrchestrator.run(
            request = SeparationRequest(
                jobId = 202L,
                jobKey = "job_stream_resume",
                stagingDir = stagingDir,
                songsRootDir = songsDir,
                manifest = manifest,
                expectedInputSha256 = TEST_INPUT_SHA256,
            ),
            audioSourceFactory = {
                ArrayAudioPcm44kSource(
                    interleaved = inputPcm,
                    estimatedDurationSeconds = estimatedSec,
                    inputSha256 = TEST_INPUT_SHA256,
                    exposeKnownTotalFrames = false,
                )
            },
        )
        assertTrue("Expected Completed outcome after streaming resume, got $resumedOutcome", resumedOutcome is SeparationOutcome.Completed)
    }

    private fun createManifest(sourceType: Int, modelId: String): ModelManifestDto = ModelManifestDto(
        schemaVersion = 1,
        modelId = modelId,
        sourceType = sourceType,
        license = ModelLicense.MIT,
        sampleRate = 44_100,
        chunkSamples = 256,
        overlapSamples = 64,
        minRamGb = if (sourceType == 2) 6 else 4,
        sha256 = TEST_MODEL_SHA256,
        nuancePitchConfThreshold = 0.75f,
    )

    private fun createFakeOrtHolder(
        manifest: ModelManifestDto,
        terminateCalled: AtomicBoolean = AtomicBoolean(false),
    ): OrtSessionHolder {
        val memoryProvider = DeviceMemoryProvider {
            DeviceMemoryInfo(
                totalRamBytes = 8_000_000_000L,
                availRamBytes = 4_000_000_000L,
                isLowMemory = false,
            )
        }
        val factory = InferenceSessionFactory { m, _, _ ->
            DeterministicFakeInferenceSession(m, terminateCalled)
        }
        return OrtSessionHolder(
            manifest = manifest,
            modelPath = "/fake/${manifest.modelId}.onnx",
            memoryProvider = memoryProvider,
            sessionFactory = factory,
            physicalCores = 4,
            modelsRootDir = null,
        )
    }

    private class DeterministicFakeInferenceSession(
        manifest: ModelManifestDto,
        private val terminateCalled: AtomicBoolean,
    ) : InferenceSession {
        private val chunkDim = manifest.chunkSamples.toLong()
        override val inputSpecs: List<TensorSpec> = listOf(
            TensorSpec(name = "mixture", shape = longArrayOf(1L, 2L, chunkDim), isFloat32 = true),
        )
        override val outputSpecs: List<TensorSpec> = if (manifest.sourceType == 1) {
            listOf(TensorSpec(name = "vocals", shape = longArrayOf(1L, 2L, chunkDim), isFloat32 = true))
        } else {
            listOf(
                TensorSpec(name = "vocals", shape = longArrayOf(1L, 2L, chunkDim), isFloat32 = true),
                TensorSpec(name = "no_vocals", shape = longArrayOf(1L, 2L, chunkDim), isFloat32 = true),
            )
        }

        override fun run(
            inputPlanar: FloatArray,
            outVocalsPlanar: FloatArray,
            outNoVocalsPlanar: FloatArray?,
            terminated: AtomicBoolean,
        ) {
            for (i in inputPlanar.indices) {
                val vocal = inputPlanar[i] * 0.65f
                outVocalsPlanar[i] = vocal
                if (outNoVocalsPlanar != null) {
                    outNoVocalsPlanar[i] = inputPlanar[i] - vocal
                }
            }
        }

        override fun requestTerminate() {
            terminateCalled.set(true)
        }

        override fun close() {}
    }

    private class ArrayAudioPcm44kSource(
        private val interleaved: FloatArray,
        override val estimatedDurationSeconds: Double,
        override val inputSha256: String,
        private val exposeKnownTotalFrames: Boolean = true,
    ) : AudioPcm44kSource {
        private val totalFrames: Long = (interleaved.size / 2).toLong()
        private var cursorFrame: Long = 0L

        override val knownTotalFrames44k: Long?
            get() = if (exposeKnownTotalFrames) totalFrames else null

        override fun skipFrames(frames: Long) {
            cursorFrame = (cursorFrame + frames).coerceIn(0L, totalFrames)
        }

        override fun readFrames(outInterleaved: FloatArray, maxFrames: Int): Int {
            val remaining = (totalFrames - cursorFrame).toInt()
            if (remaining <= 0 || maxFrames <= 0) return 0
            val toRead = minOf(remaining, maxFrames)
            val srcOffset = (cursorFrame * 2L).toInt()
            System.arraycopy(interleaved, srcOffset, outInterleaved, 0, toRead * 2)
            cursorFrame += toRead.toLong()
            return toRead
        }

        override fun close() {}
    }

    private class RecordingAudioEngineGateway(
        private val onFinalize: (corrLr: Double, outDirPath: String, outTotalSamples48k: LongArray) -> Int = { _, outDir, outTotal ->
            File(outDir, "inst.pcm").writeBytes(byteArrayOf(0))
            outTotal[0] = 48_000L
            MwStatus.OK
        },
    ) : AudioEngineGateway {
        override fun getFormatVersion(): Int = 2
        override fun getDspAlgoVersion(): Int = 1
        override fun verifyDirectBufferV2(
            directBuf: ByteBuffer,
            length: Int,
            expectedSourceMask: Int,
            verifyCrc32: Boolean,
        ): Int = MwStatus.OK
        override fun create(sampleRateHint: Int): Long = 1L
        override fun destroy(handle: Long) {}
        override fun applyCalibration(handle: Long, noiseFloorDbfs: Float, latencyOffsetSamples: Long): Int = MwStatus.OK
        override fun runCalibrationPhase(handle: Long, phase: Int, outMetrics: FloatArray): Int = MwStatus.OK
        override fun startMetronomePreview(handle: Long, bpm: Float): Int = MwStatus.OK
        override fun pollEngineEvent(handle: Long, outEvent: IntArray): Int = MwStatus.OK
        override fun startSolo(handle: Long, outUserPcmPath: String): Int = MwStatus.OK
        override fun startKaraoke(
            handle: Long,
            instPcmPath: String,
            refVocalPcmPath: String,
            outUserPcmPath: String,
            startMediaFrame: Long,
        ): Int = MwStatus.OK
        override fun stopAndFinalize(handle: Long, outCounts: LongArray, outRatios: FloatArray): Int = MwStatus.OK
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
        override fun pollRealtimeFrame(handle: Long, outMediaFrame: LongArray, outPitch: FloatArray): Int = MwStatus.OK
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
        ): Int = onFinalize(corrLr, outDirPath, outTotalSamples48k)
        override fun cancelJob(jobId: Long) {}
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

    companion object {
        private const val TEST_MODEL_SHA256 = "1111111111111111111111111111111111111111111111111111111111111111"
        private const val TEST_INPUT_SHA256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        private fun generateStereoSignal(frames: Int): FloatArray {
            val out = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val t = i.toDouble() / 44_100.0
                out[i * 2] = (0.5 * sin(2.0 * Math.PI * 220.0 * t)).toFloat()
                out[i * 2 + 1] = (0.4 * sin(2.0 * Math.PI * 330.0 * t)).toFloat()
            }
            return out
        }

        private fun readLittleEndianFloats(file: File): FloatArray {
            val bytes = file.readBytes()
            val count = bytes.size / 4
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(count) { buf.getFloat() }
        }

        private fun appendBytes(file: File, extra: ByteArray) {
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(raf.length())
                raf.write(extra)
            }
        }
    }
}
