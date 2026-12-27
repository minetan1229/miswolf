package com.miswolf.app.e2e

import com.miswolf.app.diagnosis.CompareMixCalculator
import com.miswolf.app.diagnosis.DiagnosisAnalysisPipeline
import com.miswolf.app.karaoke.KaraokeGuideTrack
import com.miswolf.app.karaoke.LrcParser
import com.miswolf.app.separation.AudioSeparationExclusivityCoordinator
import com.miswolf.app.separation.AudioStartResult
import com.miswolf.app.separation.ExclusivityState
import com.miswolf.app.separation.PauseReason
import com.miswolf.app.separation.ResumePlan
import com.miswolf.app.separation.SeparationCheckpointStore
import com.miswolf.app.separation.SeparationStartResult
import com.miswolf.app.separation.ThermalGovernor
import com.miswolf.app.separation.ThermalLevel
import com.miswolf.app.separation.ThermalStatusSource
import com.miswolf.app.storage.ActiveTakeLeaseManager
import com.miswolf.app.storage.AppSettingsSnapshot
import com.miswolf.app.storage.CacheMaintenanceController
import com.miswolf.app.storage.JsonFileAppPreferencesStore
import com.miswolf.app.storage.JsonFileLruIndexStore
import com.miswolf.app.storage.LruEntry
import com.miswolf.app.storage.LruItemKind
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.StorageLruManager
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.CompareMixPreset
import com.miswolf.app.ui.state.GrowthStateController
import com.miswolf.app.ui.state.SettingsStateController
import com.miswolf.app.ui.state.SettingsUiEvent
import com.miswolf.app.ui.state.UiEffect
import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.GuideNote as DomainGuideNote
import com.miswolf.domain.contracts.ModelLicense
import com.miswolf.domain.contracts.ModelManifestDto
import com.miswolf.domain.contracts.MwFrameFlags
import com.miswolf.domain.contracts.PhraseBoundary
import com.miswolf.domain.contracts.SeparationCheckpointDto
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.diagnosis.MwChannel
import com.miswolf.separation.SeparationThermalMode
import com.miswolf.separation.TukeyOlaMath
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.exp
import kotlin.math.sin

/**
 * M4-01 pure-Kotlin JVM end-to-end and hardening verification suite.
 * Zero android.* / androidx.* imports.
 */
class M401EndToEndHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun fullE2eKaraokeLifecycle_4gbProfile_thermalThrottle_lruEviction_growthSurvival() = runBlocking {
        val root = tempFolder.newFolder("e2e_4gb_lifecycle")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruStore = JsonFileLruIndexStore(File(root, "lru_index.json"))
        val lruManager = StorageLruManager(
            leaseManager = leaseManager,
            maxBytes = StorageLruManager.DEFAULT_MAX_BYTES,
            indexStore = lruStore,
        )
        val prefsStore = JsonFileAppPreferencesStore(File(root, "app_settings.json"))
        val maintenance = CacheMaintenanceController(layout, leaseManager, lruManager, prefsStore)
        val repository = TakeSummaryRepository(layout, lruManager)

        // 1. 4GB RAM device profile: htdemucs rejected, umxhq enforced, 512 MiB budget.
        val settingsController = SettingsStateController(
            maintenance = maintenance,
            isHtDemucsAvailable = false,
        )
        assertEquals(AppSettingsSnapshot.MODEL_UMXHQ, settingsController.uiState.value.selectedModelId)
        assertFalse(settingsController.uiState.value.isHtDemucsAvailable)
        assertEquals(AppSettingsSnapshot.CACHE_LIMIT_512_MIB, settingsController.uiState.value.cacheLimitMib)
        assertEquals(512L * 1024L * 1024L, lruManager.maxBytes)

        settingsController.onEvent(SettingsUiEvent.SelectModel(AppSettingsSnapshot.MODEL_HTDEMUCS))
        val gateEffect = withTimeout(1_000L) { settingsController.effects.first() }
        assertTrue("Expected snackbar rejecting htdemucs on 4GB profile", gateEffect is UiEffect.ShowSnackbar)
        assertEquals(AppSettingsSnapshot.MODEL_UMXHQ, settingsController.uiState.value.selectedModelId)

        // 2. Separation with exclusivity lock, thermal governor hysteresis, and checkpoint round-trip.
        val coordinator = AudioSeparationExclusivityCoordinator()
        val pauseReasons = CopyOnWriteArrayList<PauseReason>()
        val startResult = coordinator.requestStartSeparation("job_e2e_1") { reason ->
            pauseReasons.add(reason)
        }
        assertTrue(startResult is SeparationStartResult.Started)
        assertEquals(ExclusivityState.SEPARATING, coordinator.state.value)

        val thermalSource = FakeThermalStatusSource(initialStatus = 0)
        val delayClock = ControlledDelayClock()
        val thermalScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val governor = ThermalGovernor(
            scope = thermalScope,
            thermalSource = thermalSource,
            delayFn = delayClock::awaitDelay,
        )
        try {
            governor.register()
            assertEquals(ThermalLevel.NORMAL, governor.thermalLevel.value)
            assertEquals(SeparationThermalMode.NORMAL, governor.thermalLevel.value.toSeparationThermalMode())

            thermalSource.emit(2) // MODERATE -> pause
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)
            assertNull(governor.thermalLevel.value.toSeparationThermalMode())

            thermalSource.emit(3) // SEVERE -> pause
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)
            assertNull(governor.thermalLevel.value.toSeparationThermalMode())

            // Persist atomic checkpoint at chunk 2 while paused.
            val manifest = createTestManifest(sourceType = 1, modelId = AppSettingsSnapshot.MODEL_UMXHQ)
            val hop = TukeyOlaMath.computeHop(manifest.chunkSamples, manifest.overlapSamples)
            val completedChunks = 2
            val totalChunks = 5
            val totalFrames44k = hop.toLong() * (totalChunks - 1) + manifest.chunkSamples.toLong()
            val writtenFrames44k = completedChunks.toLong() * hop.toLong()
            val stagingDir = File(layout.stagingDir, "job_e2e_1").apply { mkdirs() }
            val stemBytes = ByteArray((writtenFrames44k * SeparationCheckpointStore.BYTES_PER_STEREO_FLOAT_FRAME).toInt())
            File(stagingDir, SeparationCheckpointStore.VOCALS_FILE).writeBytes(stemBytes)
            File(stagingDir, SeparationCheckpointStore.ORIG_FILE).writeBytes(stemBytes)
            val tailBytes = encodeFiniteFloatTail(manifest.overlapSamples)

            val cp = SeparationCheckpointDto(
                schemaVersion = SeparationCheckpointStore.CHECKPOINT_SCHEMA_VERSION,
                jobId = "job_e2e_1",
                stage = SeparationCheckpointStore.STAGE_INFERRING,
                songId = null,
                modelId = manifest.modelId,
                modelSha256 = manifest.sha256,
                sourceType = manifest.sourceType,
                inputSha256 = TEST_INPUT_SHA256,
                totalFrames44k = totalFrames44k,
                chunkSamples = manifest.chunkSamples,
                overlapSamples = manifest.overlapSamples,
                completedChunks = completedChunks,
                totalChunks = totalChunks,
                writtenFrames44k = writtenFrames44k,
                vocalsTailFile = SeparationCheckpointStore.VOCALS_TAIL_FILE,
                noVocalsTailFile = null,
            )
            val checkpointStore = SeparationCheckpointStore()
            checkpointStore.saveCheckpointAtomic(stagingDir, cp, tailBytes, null)

            // Recover from checkpoint and verify exact fields & tail bytes.
            val plan = checkpointStore.verifyAndRecoverForResume(stagingDir, TEST_INPUT_SHA256, manifest)
            assertTrue("Expected ResumeInferring, got $plan", plan is ResumePlan.ResumeInferring)
            val resuming = plan as ResumePlan.ResumeInferring
            assertEquals(completedChunks, resuming.checkpoint.completedChunks)
            assertEquals(writtenFrames44k, resuming.checkpoint.writtenFrames44k)
            assertTrue(tailBytes.contentEquals(resuming.vocalsTailBytes))

            // Recovery cooldown stepping: SEVERE -> MODERATE (60s) -> LIGHT (45s) -> NORMAL (45s).
            thermalSource.emit(0)
            val w1 = delayClock.awaitNextWait()
            assertEquals(ThermalGovernor.SEVERE_TO_MODERATE_COOLDOWN_MS, w1.durationMs)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)
            w1.release()
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)

            val w2 = delayClock.awaitNextWait()
            assertEquals(ThermalGovernor.MODERATE_TO_LIGHT_COOLDOWN_MS, w2.durationMs)
            w2.release()
            assertEquals(ThermalLevel.LIGHT, governor.thermalLevel.value)
            assertEquals(SeparationThermalMode.LIGHT, governor.thermalLevel.value.toSeparationThermalMode())

            val w3 = delayClock.awaitNextWait()
            assertEquals(ThermalGovernor.LIGHT_TO_NORMAL_COOLDOWN_MS, w3.durationMs)
            w3.release()
            assertEquals(ThermalLevel.NORMAL, governor.thermalLevel.value)
        } finally {
            governor.unregister()
            thermalScope.cancel()
        }

        // Preempt separation to begin karaoke audio session cleanly.
        val audioStartDeferred = async { coordinator.requestStartAudio() }
        // Let coordinator mark separation paused before stopping it.
        withTimeout(1_000L) {
            coordinator.state.first { it == ExclusivityState.PAUSING_FOR_AUDIO }
        }
        assertEquals(listOf(PauseReason.AUDIO_PREEMPT), pauseReasons)
        coordinator.onSeparationStopped()
        val audioResult = withTimeout(1_000L) { audioStartDeferred.await() }
        assertEquals(AudioStartResult.Started, audioResult)
        assertEquals(ExclusivityState.AUDIO_ACTIVE, coordinator.state.value)

        // 3. Karaoke singing: LrcParser + KaraokeGuideTrack + SingCanvasFrameState (wired 960 samples / 20ms).
        val lrcTrack = LrcParser.parse("[00:00.00]Start line\n[00:04.50]Chorus line\n")
        assertEquals("Start line", lrcTrack.findLineAt(1_000L))
        assertEquals("Chorus line", lrcTrack.findLineAt(5_000L))

        val refF0 = FloatArray(600) { Float.NaN }
        val refVoiced = BooleanArray(600)
        for (i in 0 until 400) {
            refVoiced[i] = true
            refF0[i] = 60.0f
        }
        for (i in 460 until 600) {
            refVoiced[i] = true
            refF0[i] = 64.0f
        }
        val guideTrack = KaraokeGuideTrack.fromVoicedF0Frames(refF0, refVoiced)
        assertEquals(2, guideTrack.allNotes.size)

        val frameState = SingCanvasFrameState()
        frameState.setGuideTrack(guideTrack)
        frameState.syncGuideWindow(1_000L)
        assertTrue(frameState.guideNoteCount >= 1)

        val wiredLatencySamples = 960L // 20ms at 48kHz
        for (seq in 0L until 10L) {
            val mediaFramePos = 4_800L + seq * 480L // 100ms + 10ms steps
            val accepted = frameState.ingestRealtimeFrame(
                mediaFramePos = mediaFramePos,
                dspFrameSeq = seq,
                smoothedF0Midi = 60.05f,
                voiced = true,
                latencyOffsetSamples = wiredLatencySamples,
                guideMidi = 60.0f,
            )
            assertTrue(accepted)
            assertTrue(frameState.latestDisplayFrame >= 0L)
        }
        assertEquals(4_800L + 9L * 480L - SingCanvasFrameState.DSP_DELAY_COMPENSATION_SAMPLES - wiredLatencySamples, frameState.latestDisplayFrame)
        assertTrue(frameState.latestMedianMidi.isFinite())
        assertTrue(frameState.latestMatched)
        assertTrue(frameState.rleSpanCount >= 1)

        coordinator.onAudioStopped()
        assertEquals(ExclusivityState.IDLE, coordinator.state.value)

        // 4. Diagnosis pipeline + CompareMixCalculator + TakeSummaryRepository save.
        val songId = "e2e0000000000001_12000"
        val songDir = layout.songDir(songId).apply { mkdirs() }
        File(songDir, MiswolfStorageLayout.META_JSON_FILE)
            .writeText("""{"schema_version":1,"song_id":"$songId","title":"E2E Test Song"}""", Charsets.UTF_8)

        val (userFeatures, refFeatures, rms100fps) = buildSyntheticKaraokeFeatures(frameCount = 1_000)
        val pipeline = DiagnosisAnalysisPipeline()
        val diagResult = pipeline.analyze(
            userFeatures = userFeatures,
            refFeatures = refFeatures,
            rmsDbfs100fps = rms100fps,
            waveformWidth = 256,
            takeId = "take_e2e_1",
            songId = songId,
            createdAtUtc = "2026-12-27T10:00:00Z",
        )
        assertEquals(SingingMode.KARAOKE, diagResult.summary.mode)
        assertEquals(Tier0Status.PASS, diagResult.summary.tier0Status)
        assertNotNull(diagResult.summary.karaokeMetrics)

        val compareMix = CompareMixCalculator.computeMix(
            preset = CompareMixPreset.BALANCED,
            lrSplit = true,
            refRmsDbfs = -16.0f,
            userRmsDbfs = -20.0f,
        )
        assertEquals(4.0f, compareMix.rmsMatchGainDb, 1e-4f)
        assertTrue(compareMix.refWeight.isFinite() && compareMix.userWeight.isFinite())

        val summaryToPersist = diagResult.summary.copy(
            baselineSource = BaselineSource.CALIBRATED,
        )
        repository.saveSummary(summaryToPersist)

        val userPcmFile = layout.takeUserPcmFile(songId, "take_e2e_1").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(2_048) { 42 })
        }
        lruManager.upsert(
            LruEntry(
                key = TakeSummaryRepository.lruKeyForTake(SingMode.KARAOKE, songId, "take_e2e_1"),
                kind = LruItemKind.USER_PCM,
                songId = songId,
                takeId = "take_e2e_1",
                sizeBytes = userPcmFile.length(),
                lastAccessedUtcMs = 1_000L,
                isPinned = false,
                targetFiles = listOf(userPcmFile),
            ),
        )

        // 5. Tighten budget: active lease protects user.pcm until released, then Growth survives eviction.
        lruManager.updateMaxBytes(256L)
        checkNotNull(leaseManager.acquire(ActiveTakeLeaseManager.takeKey("take_e2e_1"))).use {
            val blockedReport = lruManager.enforceBudget()
            assertTrue(blockedReport.evictedKeys.isEmpty())
            assertEquals(listOf("user:take_e2e_1"), blockedReport.skippedLeasedKeys)
            assertEquals(0L, blockedReport.bytesFreed)
            assertTrue("Leased user.pcm must survive", userPcmFile.exists())
        }
        val evictedReport = lruManager.enforceBudget()
        assertEquals(listOf("user:take_e2e_1"), evictedReport.evictedKeys)
        assertEquals(2_048L, evictedReport.bytesFreed)
        assertFalse("Released user.pcm must be evicted", userPcmFile.exists())
        assertTrue("take_summary.json must survive eviction", layout.takeSummaryFile(songId, "take_e2e_1").exists())

        val growthController = GrowthStateController(repository, lruManager)
        val growthState = growthController.uiState.value
        assertEquals(1, growthState.historyTakes.size)
        val item = growthState.historyTakes[0]
        assertEquals("take_e2e_1", item.takeId)
        assertFalse(item.hasPcmAudio)
        assertEquals(BaselineSource.CALIBRATED, item.baselineSource)
        assertEquals("E2E Test Song", item.songTitle)
        assertEquals(1, growthState.trendPoints.size)
        assertEquals("take_e2e_1", growthState.trendPoints[0].takeId)
    }

    @Test
    fun deviceProfile6GbRam_htdemucsOptIn_and_1GiBStorageBudget() {
        val root = tempFolder.newFolder("e2e_6gb_profile")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(leaseManager = leaseManager, maxBytes = StorageLruManager.HARD_MAX_BYTES)
        val prefsStore = JsonFileAppPreferencesStore(File(root, "app_settings.json"))
        val maintenance = CacheMaintenanceController(layout, leaseManager, lruManager, prefsStore)

        val settingsController = SettingsStateController(
            maintenance = maintenance,
            isHtDemucsAvailable = true,
        )
        assertTrue(settingsController.uiState.value.isHtDemucsAvailable)
        assertEquals(AppSettingsSnapshot.MODEL_UMXHQ, settingsController.uiState.value.selectedModelId)

        settingsController.onEvent(SettingsUiEvent.SelectModel(AppSettingsSnapshot.MODEL_HTDEMUCS))
        settingsController.onEvent(SettingsUiEvent.SelectCacheLimit(AppSettingsSnapshot.CACHE_LIMIT_1024_MIB))

        assertEquals(AppSettingsSnapshot.MODEL_HTDEMUCS, settingsController.uiState.value.selectedModelId)
        assertEquals(AppSettingsSnapshot.CACHE_LIMIT_1024_MIB, settingsController.uiState.value.cacheLimitMib)
        assertEquals(AppSettingsSnapshot.MODEL_HTDEMUCS, prefsStore.load().selectedModelId)
        assertEquals(AppSettingsSnapshot.CACHE_LIMIT_1024_MIB, prefsStore.load().cacheLimitMib)
        assertEquals(1_024L * 1024L * 1024L, lruManager.maxBytes)

        // Verify 1 GiB budget retains 900 MiB entry without eviction.
        val bigSongId = "6gb0000000000001_60000"
        val bigInst = layout.songInstFile(bigSongId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(16) { 1 })
        }
        val size900MiB = 900L * 1024L * 1024L
        lruManager.upsert(
            LruEntry(
                key = "song:$bigSongId",
                kind = LruItemKind.SONG_LARGE_SET,
                songId = bigSongId,
                takeId = null,
                sizeBytes = size900MiB,
                lastAccessedUtcMs = 1_000L,
                isPinned = false,
                targetFiles = listOf(bigInst),
            ),
        )
        val report = lruManager.enforceBudget()
        assertTrue(report.evictedKeys.isEmpty())
        assertEquals(0L, report.bytesFreed)
        assertEquals(size900MiB, report.remainingBytes)
        assertTrue(bigInst.exists())
    }

    @Test
    fun wiredVsBluetoothLatencyCompensation_and_ZeroClampBoundary() {
        val dspDelay = SingCanvasFrameState.DSP_DELAY_COMPENSATION_SAMPLES // 1504
        val wired = 960L          // 20ms @ 48kHz
        val btStandard = 8_640L   // 180ms @ 48kHz
        val btExtreme = 14_400L   // 300ms @ 48kHz

        // Early frames must clamp cleanly to 0 without negative values.
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(0L, wired))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(dspDelay, wired))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(dspDelay + wired - 1L, wired))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(dspDelay + wired, wired))
        assertEquals(1L, SingCanvasFrameState.computeDisplayFrame(dspDelay + wired + 1L, wired))
        assertEquals(480L, SingCanvasFrameState.computeDisplayFrame(dspDelay + 480L, -500L))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(dspDelay + wired, Long.MAX_VALUE))

        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(dspDelay + btStandard - 1L, btStandard))
        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(dspDelay + btStandard, btStandard))
        assertEquals(480L, SingCanvasFrameState.computeDisplayFrame(dspDelay + btStandard + 480L, btStandard))

        assertEquals(0L, SingCanvasFrameState.computeDisplayFrame(dspDelay + btExtreme - 10L, btExtreme))
        assertEquals(1_000L, SingCanvasFrameState.computeDisplayFrame(dspDelay + btExtreme + 1_000L, btExtreme))

        // Ingest across all three profiles and confirm non-negative displayFrame and finite state.
        val offsets = listOf(wired, btStandard, btExtreme)
        for (offset in offsets) {
            val state = SingCanvasFrameState()
            assertTrue(
                state.ingestRealtimeFrame(
                    mediaFramePos = 1_000L,
                    dspFrameSeq = 1L,
                    smoothedF0Midi = 60.0f,
                    voiced = true,
                    latencyOffsetSamples = offset,
                    guideMidi = 60.0f,
                ),
            )
            assertEquals(0L, state.latestDisplayFrame)

            val latePos = dspDelay + offset + 4_800L
            assertTrue(
                state.ingestRealtimeFrame(
                    mediaFramePos = latePos,
                    dspFrameSeq = 2L,
                    smoothedF0Midi = 60.0f,
                    voiced = true,
                    latencyOffsetSamples = offset,
                    guideMidi = 60.0f,
                ),
            )
            assertEquals(4_800L, state.latestDisplayFrame)
            assertTrue(state.timesMs[1] >= 0L)
        }
    }

    @Test
    fun thermalGovernor_fullHysteresisCycle_and_MultiDeviceApiBoundary() = runBlocking {
        val source = FakeThermalStatusSource(initialStatus = 0)
        val clock = ControlledDelayClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val governor = ThermalGovernor(
            scope = scope,
            thermalSource = source,
            delayFn = clock::awaitDelay,
        )
        try {
            governor.register()
            assertEquals(ThermalLevel.NORMAL, governor.thermalLevel.value)
            assertEquals(SeparationThermalMode.NORMAL, governor.thermalLevel.value.toSeparationThermalMode())

            // NONE(0) -> LIGHT(1) -> MODERATE(2) -> SEVERE(3) -> CRITICAL(4) -> SHUTDOWN(6)
            source.emit(1)
            assertEquals(ThermalLevel.LIGHT, governor.thermalLevel.value)
            assertEquals(SeparationThermalMode.LIGHT, governor.thermalLevel.value.toSeparationThermalMode())
            assertEquals(250L, governor.interChunkCooldownMs(500L))
            assertEquals(250L, governor.interChunkCooldownMs(1_250L))
            assertEquals(251L, governor.interChunkCooldownMs(1_251L))
            assertEquals(400L, governor.interChunkCooldownMs(2_000L))

            source.emit(2)
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)
            assertNull(governor.thermalLevel.value.toSeparationThermalMode())

            source.emit(3)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)
            assertNull(governor.thermalLevel.value.toSeparationThermalMode())

            assertEquals(ThermalLevel.SEVERE, ThermalLevel.fromOsThermalStatus(4))
            source.emit(4)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)

            source.emit(6)
            assertEquals(ThermalLevel.SEVERE, governor.thermalLevel.value)

            // Step down via actual ThermalGovernor cooldowns: 60s -> 45s -> 45s.
            source.emit(0)
            val severeToMod = clock.awaitNextWait()
            assertEquals(ThermalGovernor.SEVERE_TO_MODERATE_COOLDOWN_MS, severeToMod.durationMs)
            assertEquals(60_000L, severeToMod.durationMs)
            severeToMod.release()
            assertEquals(ThermalLevel.MODERATE, governor.thermalLevel.value)

            val modToLight = clock.awaitNextWait()
            assertEquals(ThermalGovernor.MODERATE_TO_LIGHT_COOLDOWN_MS, modToLight.durationMs)
            assertEquals(45_000L, modToLight.durationMs)
            modToLight.release()
            assertEquals(ThermalLevel.LIGHT, governor.thermalLevel.value)

            val lightToNormal = clock.awaitNextWait()
            assertEquals(ThermalGovernor.LIGHT_TO_NORMAL_COOLDOWN_MS, lightToNormal.durationMs)
            assertEquals(45_000L, lightToNormal.durationMs)
            lightToNormal.release()
            assertEquals(ThermalLevel.NORMAL, governor.thermalLevel.value)
            assertEquals(SeparationThermalMode.NORMAL, governor.thermalLevel.value.toSeparationThermalMode())
        } finally {
            governor.unregister()
            scope.cancel()
        }
    }

    @Test
    fun activeTakeLease_protectsRecordingAndPlaybackTakeDuringLruBudgetEnforcement() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("lease_lru_protection"))
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(leaseManager = leaseManager, maxBytes = 600L)

        val activeTakeId = "take_active_leased"
        val oldTakeId = "take_old_unleased"
        val songId = "lease00000000001_10000"

        val activePcm = layout.takeUserPcmFile(songId, activeTakeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(500) { 1 })
        }
        val oldPcm = layout.takeUserPcmFile(songId, oldTakeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(500) { 2 })
        }

        // Active take is older (would be evicted first if unleased).
        lruManager.upsert(
            LruEntry(
                key = "user:$activeTakeId",
                kind = LruItemKind.USER_PCM,
                songId = songId,
                takeId = activeTakeId,
                sizeBytes = 500L,
                lastAccessedUtcMs = 1_000L,
                isPinned = false,
                targetFiles = listOf(activePcm),
            ),
        )
        lruManager.upsert(
            LruEntry(
                key = "user:$oldTakeId",
                kind = LruItemKind.USER_PCM,
                songId = songId,
                takeId = oldTakeId,
                sizeBytes = 500L,
                lastAccessedUtcMs = 2_000L,
                isPinned = false,
                targetFiles = listOf(oldPcm),
            ),
        )

        checkNotNull(leaseManager.acquire(ActiveTakeLeaseManager.takeKey(activeTakeId))).use {
            val report1 = lruManager.enforceBudget()
            assertEquals(listOf("user:$oldTakeId"), report1.evictedKeys)
            assertEquals(listOf("user:$activeTakeId"), report1.skippedLeasedKeys)
            assertEquals(500L, report1.bytesFreed)
            assertTrue("Leased active take must survive eviction", activePcm.exists())
            assertFalse("Unleased take must be evicted to satisfy budget", oldPcm.exists())
            assertEquals(500L, report1.remainingBytes)

            // Now tighten budget further while leased -> still protected.
            lruManager.updateMaxBytes(100L)
            val report2 = lruManager.enforceBudget()
            assertTrue(report2.evictedKeys.isEmpty())
            assertEquals(listOf("user:$activeTakeId"), report2.skippedLeasedKeys)
            assertEquals(0L, report2.bytesFreed)
            assertTrue(activePcm.exists())
        }

        // Lease released -> verify eviction succeeds.
        val report3 = lruManager.enforceBudget()
        assertEquals(listOf("user:$activeTakeId"), report3.evictedKeys)
        assertEquals(500L, report3.bytesFreed)
        assertFalse(activePcm.exists())
        assertEquals(0L, report3.remainingBytes)
    }

    @Test
    fun soloE2eLifecycle_and_growthSurvival() {
        val root = tempFolder.newFolder("e2e_solo_lifecycle")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(
            leaseManager = leaseManager,
            maxBytes = StorageLruManager.DEFAULT_MAX_BYTES,
            indexStore = JsonFileLruIndexStore(File(root, "lru_index.json")),
        )
        val repository = TakeSummaryRepository(layout, lruManager)

        val (userFeatures, _, rms100fps) = buildSyntheticKaraokeFeatures(frameCount = 1_000)
        val pipeline = DiagnosisAnalysisPipeline()
        val takeId = "take_solo_e2e_1"
        val diagResult = pipeline.analyze(
            userFeatures = userFeatures,
            refFeatures = null,
            rmsDbfs100fps = rms100fps,
            waveformWidth = 256,
            takeId = takeId,
            songId = null,
            createdAtUtc = "2026-12-27T11:00:00Z",
        )
        assertEquals(SingingMode.SOLO, diagResult.summary.mode)
        assertNull(diagResult.summary.songId)
        assertNull(diagResult.summary.karaokeMetrics)

        val soloSummary = diagResult.summary.copy(
            baselineSource = BaselineSource.AUTO_INFERRED,
        )
        repository.saveSummary(soloSummary)

        val userPcmFile = layout.soloTakeUserPcmFile(takeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1_024) { 7 })
        }
        val soloLruKey = TakeSummaryRepository.lruKeyForTake(SingMode.SOLO, null, takeId)
        lruManager.upsert(
            LruEntry(
                key = soloLruKey,
                kind = LruItemKind.USER_PCM,
                songId = null,
                takeId = takeId,
                sizeBytes = userPcmFile.length(),
                lastAccessedUtcMs = 1_000L,
                isPinned = false,
                targetFiles = listOf(userPcmFile),
            ),
        )

        lruManager.updateMaxBytes(256L)
        val evictedReport = lruManager.enforceBudget()
        assertEquals(listOf(soloLruKey), evictedReport.evictedKeys)
        assertEquals(1_024L, evictedReport.bytesFreed)
        assertFalse("Evicted solo user.pcm must be deleted", userPcmFile.exists())
        assertTrue("Solo take_summary.json must survive eviction", layout.soloTakeSummaryFile(takeId).exists())

        val growthController = GrowthStateController(repository, lruManager)
        val growthState = growthController.uiState.value
        assertEquals(1, growthState.historyTakes.size)
        val item = growthState.historyTakes[0]
        assertEquals(takeId, item.takeId)
        assertEquals(SingMode.SOLO, item.mode)
        assertEquals(BaselineSource.AUTO_INFERRED, item.baselineSource)
        assertFalse(item.hasPcmAudio)
    }

    private fun buildSyntheticKaraokeFeatures(
        frameCount: Int,
    ): Triple<ExtractedFeaturesDto, ExtractedFeaturesDto, FloatArray> {
        val phrases = listOf(PhraseBoundary(0, 450), PhraseBoundary(500, 950))
        val guideNotes = listOf(
            DomainGuideNote(20, 430, 60 * 4, 0x01, 60.0f, 0.92f),
            DomainGuideNote(520, 930, 64 * 4, 0x01, 64.0f, 0.92f),
        )
        val userSoa = FloatArray(MwChannel.NUM_CHANNELS * frameCount)
        val userFlags = ByteArray(frameCount)
        val refSoa = FloatArray(MwChannel.NUM_CHANNELS * frameCount)
        val refFlags = ByteArray(frameCount)
        val rms100fps = FloatArray(frameCount)

        for (f in 0 until frameCount) {
            val voiced = (f in 0 until 450) || (f in 500 until 950)
            if (!voiced) {
                rms100fps[f] = -58.0f
                userSoa[MwChannel.RMS_DBFS * frameCount + f] = -58.0f
                refSoa[MwChannel.RMS_DBFS * frameCount + f] = -55.0f
                continue
            }
            val baseMidi = if (f < 450) 60.0f else 64.0f
            val localOnset = f % 100
            val flux = exp(-(localOnset * localOnset) / 18.0).toFloat()
            val rmsVal = -20.0f + 4.0f * sin(f * 0.02).toFloat()
            rms100fps[f] = rmsVal

            refFlags[f] = MwFrameFlags.FLAG_VOICED.toByte()
            refSoa[MwChannel.F0_MIDI * frameCount + f] = baseMidi
            refSoa[MwChannel.PITCH_CONF * frameCount + f] = 0.92f
            refSoa[MwChannel.VOICED_MASK * frameCount + f] = 1.0f
            refSoa[MwChannel.RMS_DBFS * frameCount + f] = -20.0f + 3.0f * sin(f * 0.02).toFloat()
            refSoa[MwChannel.HNR_DB * frameCount + f] = 18.0f
            refSoa[MwChannel.CPP_DB * frameCount + f] = 14.0f
            refSoa[MwChannel.SPECTRAL_FLUX * frameCount + f] = flux
            refSoa[MwChannel.SINGER_CORE_DB * frameCount + f] = -6.0f
            refSoa[MwChannel.CENTROID_HZ * frameCount + f] = 1800.0f

            userFlags[f] = (MwFrameFlags.FLAG_VOICED or MwFrameFlags.FLAG_JITTER_SHIMMER_VALID).toByte()
            userSoa[MwChannel.F0_MIDI * frameCount + f] = baseMidi + 0.05f * sin(f * 0.15).toFloat()
            userSoa[MwChannel.PITCH_CONF * frameCount + f] = 0.90f
            userSoa[MwChannel.VOICED_MASK * frameCount + f] = 1.0f
            userSoa[MwChannel.RMS_DBFS * frameCount + f] = rmsVal
            userSoa[MwChannel.HNR_DB * frameCount + f] = 17.5f
            userSoa[MwChannel.CPP_DB * frameCount + f] = 13.5f
            userSoa[MwChannel.SPECTRAL_FLUX * frameCount + f] = flux
            userSoa[MwChannel.SINGER_CORE_DB * frameCount + f] = -6.5f
            userSoa[MwChannel.CENTROID_HZ * frameCount + f] = 1850.0f
            userSoa[MwChannel.JITTER_PCT * frameCount + f] = 0.8f
            userSoa[MwChannel.SHIMMER_PCT * frameCount + f] = 2.5f
        }

        val userFeatures = ExtractedFeaturesDto(
            sourceType = 3,
            frameCount = frameCount,
            totalSamples = frameCount.toLong() * 480L,
            globalValidFlags = 0,
            tuningOffsetCent = 0.0f,
            soaFeatures = userSoa,
            frameFlags = userFlags,
            phraseBoundaries = phrases,
            guideNotes = emptyList(),
            vibratoSpans = emptyList(),
            scoopSpans = emptyList(),
        )
        val refFeatures = ExtractedFeaturesDto(
            sourceType = 1,
            frameCount = frameCount,
            totalSamples = frameCount.toLong() * 480L,
            globalValidFlags = 3,
            tuningOffsetCent = 0.0f,
            soaFeatures = refSoa,
            frameFlags = refFlags,
            phraseBoundaries = phrases,
            guideNotes = guideNotes,
            vibratoSpans = emptyList(),
            scoopSpans = emptyList(),
        )
        return Triple(userFeatures, refFeatures, rms100fps)
    }

    private fun createTestManifest(sourceType: Int, modelId: String): ModelManifestDto =
        ModelManifestDto(
            schemaVersion = 1,
            modelId = modelId,
            sourceType = sourceType,
            license = ModelLicense.MIT,
            sampleRate = 44_100,
            chunkSamples = 1024,
            overlapSamples = 256,
            minRamGb = if (sourceType == 2) 6 else 4,
            sha256 = "a".repeat(64),
            nuancePitchConfThreshold = 0.75f,
        )

    private fun encodeFiniteFloatTail(overlapSamples: Int): ByteArray {
        val floatCount = overlapSamples * 2 // stereo
        val buf = ByteBuffer.allocate(floatCount * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until floatCount) {
            buf.putFloat(0.01f * (i % 10))
        }
        return buf.array()
    }

    private class FakeThermalStatusSource(initialStatus: Int) : ThermalStatusSource {
        @Volatile
        private var status: Int = initialStatus
        private val listeners = CopyOnWriteArrayList<(Int) -> Unit>()

        override fun currentStatus(): Int = status

        override fun addListener(listener: (Int) -> Unit) {
            listeners.add(listener)
        }

        override fun removeListener(listener: (Int) -> Unit) {
            listeners.remove(listener)
        }

        fun emit(newStatus: Int) {
            status = newStatus
            for (listener in listeners) {
                listener(newStatus)
            }
        }
    }

    private class ControlledDelayClock {
        class PendingWait(
            val durationMs: Long,
            private val gate: CompletableDeferred<Unit>,
        ) {
            fun release() {
                gate.complete(Unit)
            }
        }

        private val lock = Any()
        private val queue = ArrayDeque<PendingWait>()
        private val waiters = ArrayDeque<CompletableDeferred<PendingWait>>()

        suspend fun awaitDelay(durationMs: Long) {
            val gate = CompletableDeferred<Unit>()
            val pending = PendingWait(durationMs, gate)
            val waiterToNotify: CompletableDeferred<PendingWait>?
            synchronized(lock) {
                if (waiters.isNotEmpty()) {
                    waiterToNotify = waiters.removeFirst()
                } else {
                    queue.addLast(pending)
                    waiterToNotify = null
                }
            }
            waiterToNotify?.complete(pending)
            gate.await()
        }

        suspend fun awaitNextWait(): PendingWait {
            val existing: PendingWait?
            val waiter: CompletableDeferred<PendingWait>?
            synchronized(lock) {
                if (queue.isNotEmpty()) {
                    existing = queue.removeFirst()
                    waiter = null
                } else {
                    existing = null
                    waiter = CompletableDeferred<PendingWait>().also { waiters.addLast(it) }
                }
            }
            return existing ?: withTimeout(1_000L) {
                assertTrue(waiter != null)
                waiter!!.await()
            }
        }
    }

    companion object {
        private const val TEST_INPUT_SHA256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
