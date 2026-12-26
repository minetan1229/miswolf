package com.miswolf.separation

import com.miswolf.domain.contracts.ModelManifestDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class OrtSessionLifecycleTest {

    private val validSha = "a".repeat(64)
    private val testUmxhq = BuiltinModelPresets.umxhqVocalsV1(validSha).copy(
        chunkSamples = 1024,
        overlapSamples = 256,
    )
    private val testHtdemucs = BuiltinModelPresets.htdemucsFp16WeightsV1(validSha).copy(
        chunkSamples = 1024,
        overlapSamples = 256,
    )
    private val ampleMemory = DeviceMemoryProvider {
        DeviceMemoryInfo(
            totalRamBytes = 8_000_000_000L,
            availRamBytes = 4_000L * 1024L * 1024L,
            isLowMemory = false,
        )
    }

    private class MockInferenceSession(
        manifest: ModelManifestDto,
        private val onRun: (
            inputPlanar: FloatArray,
            outVocalsPlanar: FloatArray,
            outNoVocalsPlanar: FloatArray?,
            terminated: AtomicBoolean,
        ) -> Unit = { input, vocals, noVocals, _ ->
            for (i in vocals.indices) {
                vocals[i] = input[i] * 0.5f
            }
            if (noVocals != null) {
                for (i in noVocals.indices) {
                    noVocals[i] = input[i] * 0.5f
                }
            }
        },
    ) : InferenceSession {
        val runCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val terminateCount = AtomicInteger(0)

        override val inputSpecs: List<TensorSpec> = listOf(
            TensorSpec("input", longArrayOf(1L, 2L, manifest.chunkSamples.toLong()), true),
        )
        override val outputSpecs: List<TensorSpec> = buildList {
            add(TensorSpec("vocals", longArrayOf(1L, 2L, manifest.chunkSamples.toLong()), true))
            if (manifest.sourceType == 2) {
                add(TensorSpec("no_vocals", longArrayOf(1L, 2L, manifest.chunkSamples.toLong()), true))
            }
        }

        override fun run(
            inputPlanar: FloatArray,
            outVocalsPlanar: FloatArray,
            outNoVocalsPlanar: FloatArray?,
            terminated: AtomicBoolean,
        ) {
            runCount.incrementAndGet()
            onRun(inputPlanar, outVocalsPlanar, outNoVocalsPlanar, terminated)
        }

        override fun requestTerminate() {
            terminateCount.incrementAndGet()
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun configFactoryAppliesThreadIsolationThermalModesAndInvariants() {
        val normal8 = OrtSessionConfigFactory.create(SeparationThermalMode.NORMAL, physicalCores = 8)
        assertEquals(1, normal8.ortIntraOpThreads)
        assertEquals(1, normal8.ortInterOpThreads)
        assertEquals("0", normal8.allowIntraOpSpinning)
        assertTrue(normal8.memoryPatternOptimization)
        assertEquals("BASIC_OPT", normal8.optimizationLevel)
        assertEquals(2, normal8.xnnpackIntraOpThreads)
        assertEquals(2, normal8.cpuFallbackIntraOpThreads)
        assertTrue(normal8.fallbackToCpuEp)

        val normal1 = OrtSessionConfigFactory.create(SeparationThermalMode.NORMAL, physicalCores = 1)
        assertEquals(1, normal1.xnnpackIntraOpThreads)
        assertEquals(1, normal1.cpuFallbackIntraOpThreads)

        val light8 = OrtSessionConfigFactory.create(SeparationThermalMode.LIGHT, physicalCores = 8)
        assertEquals(1, light8.ortIntraOpThreads)
        assertEquals(1, light8.ortInterOpThreads)
        assertEquals("0", light8.allowIntraOpSpinning)
        assertEquals(1, light8.xnnpackIntraOpThreads)
        assertEquals(1, light8.cpuFallbackIntraOpThreads)

        // Direct construction with illegal thread counts or spinning must fail
        try {
            OrtSessionConfig(ortIntraOpThreads = 2, xnnpackIntraOpThreads = 2)
            fail("Expected IllegalArgumentException for ortIntraOpThreads != 1")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        try {
            OrtSessionConfig(allowIntraOpSpinning = "1", xnnpackIntraOpThreads = 1)
            fail("Expected IllegalArgumentException for allowIntraOpSpinning != '0'")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun fullMultiChunkLifecycleUmxhqSingleStem() {
        runFullLifecycleCheck(testUmxhq, expectNoVocals = false)
    }

    @Test
    fun fullMultiChunkLifecycleHtdemucsTwoStem() {
        runFullLifecycleCheck(testHtdemucs, expectNoVocals = true)
    }

    private fun runFullLifecycleCheck(manifest: ModelManifestDto, expectNoVocals: Boolean) {
        val c = manifest.chunkSamples
        val o = manifest.overlapSamples
        val hop = TukeyOlaMath.computeHop(c, o)
        val totalFrames = 2500L
        val totalChunks = TukeyOlaMath.computeTotalChunks(totalFrames, c, o)

        val mockSession = MockInferenceSession(manifest)
        val holder = OrtSessionHolder(
            manifest = manifest,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> mockSession },
            physicalCores = 8,
        )

        assertEquals(SeparationOpenResult.Opened, holder.open())
        val reconstructedVocals = FloatArray(totalFrames.toInt() * 2)
        val reconstructedNoVocals = if (expectNoVocals) FloatArray(totalFrames.toInt() * 2) else null
        var cursor = 0

        for (chunkIdx in 0 until totalChunks) {
            val start = TukeyOlaMath.computeChunkStartFrame(chunkIdx, hop).toInt()
            val validFrames = minOf(c, (totalFrames - start).toInt())
            val inputInterleaved = FloatArray(validFrames * 2) { 1.0f }

            val result = holder.runChunk(chunkIdx, totalChunks, totalFrames, inputInterleaved, validFrames)
            assertTrue("Expected Success on chunk $chunkIdx, got $result", result is SeparationChunkResult.Success)
            val success = result as SeparationChunkResult.Success
            System.arraycopy(
                success.vocalsInterleaved,
                0,
                reconstructedVocals,
                cursor * 2,
                success.committedFrames * 2,
            )
            if (expectNoVocals) {
                val noVocals = success.noVocalsInterleaved
                assertTrue("Expected non-null noVocals for htdemucs", noVocals != null)
                System.arraycopy(
                    noVocals!!,
                    0,
                    reconstructedNoVocals!!,
                    cursor * 2,
                    success.committedFrames * 2,
                )
            } else {
                assertEquals(null, success.noVocalsInterleaved)
            }
            cursor += success.committedFrames
        }

        assertEquals(totalFrames.toInt(), cursor)
        for (i in reconstructedVocals.indices) {
            assertTrue(
                "Vocals sample $i mismatch: ${reconstructedVocals[i]}",
                abs(reconstructedVocals[i] - 0.5f) < 1e-6f,
            )
            if (reconstructedNoVocals != null) {
                assertTrue(
                    "NoVocals sample $i mismatch: ${reconstructedNoVocals[i]}",
                    abs(reconstructedNoVocals[i] - 0.5f) < 1e-6f,
                )
            }
        }

        holder.close()
        assertTrue(holder.isClosed())
        assertEquals(1, mockSession.closeCount.get())
        assertEquals(totalChunks, mockSession.runCount.get())
    }

    @Test
    fun cancellationExceptionClosesSessionAndRethrows() {
        val mockSession = MockInferenceSession(testUmxhq) { _, _, _, _ ->
            throw CancellationException("job cancelled")
        }
        val holder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> mockSession },
        )
        assertEquals(SeparationOpenResult.Opened, holder.open())

        try {
            holder.runChunk(0, 1, 512L, FloatArray(1024), 512)
            fail("Expected CancellationException to be rethrown")
        } catch (_: CancellationException) {
            // Expected
        }
        assertTrue(holder.isClosed())
        assertEquals(1, mockSession.closeCount.get())
    }

    @Test
    fun outOfMemoryErrorClosesSessionAndReturnsOomStatus() {
        val mockSession = MockInferenceSession(testUmxhq) { _, _, _, _ ->
            throw OutOfMemoryError("native OOM")
        }
        val holder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> mockSession },
        )
        assertEquals(SeparationOpenResult.Opened, holder.open())

        val result = holder.runChunk(0, 1, 512L, FloatArray(1024), 512)
        assertTrue(result is SeparationChunkResult.Error)
        val err = result as SeparationChunkResult.Error
        assertEquals(SeparationStatus.ERR_OUT_OF_MEMORY, err.statusCode)
        assertTrue(holder.isClosed())
        assertEquals(1, mockSession.closeCount.get())
    }

    @Test
    fun inferenceRuntimeExceptionMapsCorruptAndInternalStatusesAndClosesSession() {
        val corruptSession = MockInferenceSession(testUmxhq) { _, _, _, _ ->
            throw InferenceRuntimeException("bad model protobuf", isCorruptModel = true)
        }
        val corruptHolder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> corruptSession },
        )
        assertEquals(SeparationOpenResult.Opened, corruptHolder.open())
        val corruptRes = corruptHolder.runChunk(0, 1, 512L, FloatArray(1024), 512)
        assertTrue(corruptRes is SeparationChunkResult.Error)
        assertEquals(
            SeparationStatus.ERR_FORMAT_CORRUPT,
            (corruptRes as SeparationChunkResult.Error).statusCode,
        )
        assertTrue(corruptHolder.isClosed())
        assertEquals(1, corruptSession.closeCount.get())

        val internalSession = MockInferenceSession(testUmxhq) { _, _, _, _ ->
            throw InferenceRuntimeException("unexpected ORT failure", isCorruptModel = false)
        }
        val internalHolder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> internalSession },
        )
        assertEquals(SeparationOpenResult.Opened, internalHolder.open())
        val internalRes = internalHolder.runChunk(0, 1, 512L, FloatArray(1024), 512)
        assertTrue(internalRes is SeparationChunkResult.Error)
        assertEquals(
            SeparationStatus.ERR_INTERNAL,
            (internalRes as SeparationChunkResult.Error).statusCode,
        )
        assertTrue(internalHolder.isClosed())
        assertEquals(1, internalSession.closeCount.get())
    }

    @Test
    fun requestTerminateForwardsToSessionAndReturnsErrCancelled() {
        val mockSession = MockInferenceSession(testUmxhq)
        val holder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> mockSession },
        )
        assertEquals(SeparationOpenResult.Opened, holder.open())

        holder.requestTerminate()
        assertEquals(1, mockSession.terminateCount.get())

        val result = holder.runChunk(0, 1, 512L, FloatArray(1024), 512)
        assertTrue(result is SeparationChunkResult.Error)
        assertEquals(0, mockSession.runCount.get())
        assertEquals(
            SeparationStatus.ERR_CANCELLED,
            (result as SeparationChunkResult.Error).statusCode,
        )

        holder.close()
        assertEquals(1, mockSession.closeCount.get())
    }

    @Test
    fun openRejectsThermalModeChangeAndPreTermination() {
        val mockSession = MockInferenceSession(testUmxhq)
        val holder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> mockSession },
        )
        assertEquals(SeparationOpenResult.Opened, holder.open(SeparationThermalMode.NORMAL))
        // Same thermal mode is idempotent
        assertEquals(SeparationOpenResult.Opened, holder.open(SeparationThermalMode.NORMAL))
        // Different thermal mode while open must be rejected explicitly
        val mismatch = holder.open(SeparationThermalMode.LIGHT)
        assertTrue(mismatch is SeparationOpenResult.Rejected)
        assertEquals(SeparationStatus.ERR_INVALID_ARG, (mismatch as SeparationOpenResult.Rejected).statusCode)
        holder.close()

        // Terminated before open() must not swallow termination
        val preTermSession = MockInferenceSession(testUmxhq)
        val preTermHolder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> preTermSession },
        )
        preTermHolder.requestTerminate()
        val openRes = preTermHolder.open()
        assertTrue(openRes is SeparationOpenResult.Rejected)
        assertEquals(SeparationStatus.ERR_CANCELLED, (openRes as SeparationOpenResult.Rejected).statusCode)
    }

    @Test
    fun openWithModelsRootDirEnforcesPathContainmentAndSha256() {
        val rootDir = Files.createTempDirectory("miswolf_models_root_").toFile()
        val outsideFile = Files.createTempFile("miswolf_escape_", ".onnx").toFile()
        try {
            val validFile = File(rootDir, "umxhq.onnx")
            validFile.writeText("verified-onnx-model-payload")
            outsideFile.writeText("evil-payload")
            val realSha = ModelFileVerifier.computeSha256Hex(validFile)
            val manifest = testUmxhq.copy(sha256 = realSha)

            // Escaping rootDir is rejected
            val escapeHolder = OrtSessionHolder(
                manifest = manifest,
                modelPath = outsideFile.absolutePath,
                memoryProvider = ampleMemory,
                sessionFactory = { _, _, _ -> MockInferenceSession(manifest) },
                modelsRootDir = rootDir,
            )
            val escapeRes = escapeHolder.open()
            assertTrue(escapeRes is SeparationOpenResult.Rejected)
            assertEquals(SeparationStatus.ERR_INVALID_ARG, (escapeRes as SeparationOpenResult.Rejected).statusCode)

            // Wrong SHA-256 is rejected
            val badShaManifest = testUmxhq.copy(sha256 = "b".repeat(64))
            val badShaHolder = OrtSessionHolder(
                manifest = badShaManifest,
                modelPath = validFile.absolutePath,
                memoryProvider = ampleMemory,
                sessionFactory = { _, _, _ -> MockInferenceSession(badShaManifest) },
                modelsRootDir = rootDir,
            )
            val badShaRes = badShaHolder.open()
            assertTrue(badShaRes is SeparationOpenResult.Rejected)
            assertEquals(SeparationStatus.ERR_FORMAT_CORRUPT, (badShaRes as SeparationOpenResult.Rejected).statusCode)

            // Valid contained file with matching SHA-256 opens cleanly
            val okHolder = OrtSessionHolder(
                manifest = manifest,
                modelPath = validFile.absolutePath,
                memoryProvider = ampleMemory,
                sessionFactory = { _, _, _ -> MockInferenceSession(manifest) },
                modelsRootDir = rootDir,
            )
            assertEquals(SeparationOpenResult.Opened, okHolder.open())
            okHolder.close()
        } finally {
            rootDir.deleteRecursively()
            outsideFile.delete()
        }
    }

    @Test
    fun concurrentCloseWaitsForInFlightRunChunkAndReleasesExactlyOnce() {
        val runEntered = CountDownLatch(1)
        val allowRunExit = CountDownLatch(1)
        val mockSession = MockInferenceSession(testUmxhq) { _, _, _, _ ->
            runEntered.countDown()
            assertTrue(allowRunExit.await(5, TimeUnit.SECONDS))
        }
        val holder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> mockSession },
        )
        assertEquals(SeparationOpenResult.Opened, holder.open())

        var chunkResult: SeparationChunkResult? = null
        val runThread = Thread {
            chunkResult = holder.runChunk(0, 1, 512L, FloatArray(1024), 512)
        }
        runThread.start()
        assertTrue(runEntered.await(5, TimeUnit.SECONDS))

        val close1Done = CountDownLatch(1)
        val close2Done = CountDownLatch(1)
        val closeThread1 = Thread {
            holder.close()
            close1Done.countDown()
        }
        val closeThread2 = Thread {
            holder.close()
            close2Done.countDown()
        }
        closeThread1.start()
        closeThread2.start()

        // Neither close() may return before native session close has actually happened
        Thread.sleep(50)
        assertEquals(1, close1Done.count)
        assertEquals(1, close2Done.count)
        assertTrue("close() must signal requestTerminate() while chunk is in flight", mockSession.terminateCount.get() >= 1)

        allowRunExit.countDown()
        assertTrue(close1Done.await(5, TimeUnit.SECONDS))
        assertTrue(close2Done.await(5, TimeUnit.SECONDS))
        runThread.join(5000)

        assertTrue(holder.isClosed())
        assertEquals(1, mockSession.closeCount.get())
        assertTrue(chunkResult is SeparationChunkResult.Error)
        assertEquals(SeparationStatus.ERR_CANCELLED, (chunkResult as SeparationChunkResult.Error).statusCode)
    }

    @Test
    fun doubleCloseIsIdempotentAndRunChunkAfterCloseDoesNotInvokeSession() {
        val mockSession = MockInferenceSession(testUmxhq)
        val holder = OrtSessionHolder(
            manifest = testUmxhq,
            modelPath = "/tmp/fake_model.onnx",
            memoryProvider = ampleMemory,
            sessionFactory = { _, _, _ -> mockSession },
        )
        assertEquals(SeparationOpenResult.Opened, holder.open())

        holder.close()
        holder.close()
        assertTrue(holder.isClosed())
        assertEquals(1, mockSession.closeCount.get())

        val result = holder.runChunk(0, 1, 512L, FloatArray(1024), 512)
        assertTrue(result is SeparationChunkResult.Error)
        assertEquals(0, mockSession.runCount.get())
    }
}
