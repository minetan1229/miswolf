package com.miswolf.app.karaoke

import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.app.storage.ActiveTakeLeaseManager
import com.miswolf.app.storage.AppSettingsSnapshot
import com.miswolf.app.storage.CacheMaintenanceController
import com.miswolf.app.storage.JsonFileAppPreferencesStore
import com.miswolf.app.storage.LruEntry
import com.miswolf.app.storage.LruItemKind
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.StorageLruManager
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.navigation.SingRoute
import com.miswolf.app.ui.state.DeleteTarget
import com.miswolf.app.ui.state.KaraokeStateController
import com.miswolf.app.ui.state.KaraokeUiEvent
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.SeparationMiniBarAction
import com.miswolf.app.ui.state.SettingsStateController
import com.miswolf.app.ui.state.SettingsUiEvent
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.state.UiEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class KaraokeImportAndSettingsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun validatorRejectsOverTenMinutesAndAcceptsExactTenMinutes() {
        val overTenMin = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A1",
                displayName = "long_song.mp3",
                mimeType = "audio/mpeg",
                durationMs = KaraokeImportValidator.MAX_DURATION_MS + 1L,
            ),
        )
        assertTrue(overTenMin is ImportValidationResult.Rejected)
        val rejected = overTenMin as ImportValidationResult.Rejected
        assertEquals(MwStatus.ERR_SONG_TOO_LONG, rejected.statusCode)
        assertTrue(rejected.userMessage.contains("10分"))

        val exactTenMin = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A2",
                displayName = "exact_ten.flac",
                mimeType = "audio/flac; charset=utf-8",
                durationMs = KaraokeImportValidator.MAX_DURATION_MS,
            ),
        )
        assertTrue(exactTenMin is ImportValidationResult.Valid)
        assertEquals("exact_ten", (exactTenMin as ImportValidationResult.Valid).sanitizedTitle)
    }

    @Test
    fun validatorRejectsBlankNonContentUriInvalidMimeAndNonPositiveDuration() {
        val blankUri = KaraokeImportValidator.validate(
            SafAudioMetadata(uri = "   ", displayName = "a.mp3", mimeType = "audio/mpeg", durationMs = 10_000L),
        )
        assertEquals(MwStatus.ERR_INVALID_ARG, (blankUri as ImportValidationResult.Rejected).statusCode)

        val fileUri = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "file:///sdcard/Music/song.mp3",
                displayName = "song.mp3",
                mimeType = "audio/mpeg",
                durationMs = 10_000L,
            ),
        )
        assertEquals(MwStatus.ERR_INVALID_ARG, (fileUri as ImportValidationResult.Rejected).statusCode)

        val badMime = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A3",
                displayName = "video.mp4",
                mimeType = "video/mp4",
                durationMs = 10_000L,
            ),
        )
        assertEquals(MwStatus.ERR_FORMAT_CORRUPT, (badMime as ImportValidationResult.Rejected).statusCode)

        val emptyAudioSubtype = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A4",
                displayName = "track.mp3",
                mimeType = "audio/   ",
                durationMs = 10_000L,
            ),
        )
        assertEquals(MwStatus.ERR_FORMAT_CORRUPT, (emptyAudioSubtype as ImportValidationResult.Rejected).statusCode)

        val blankMimeUnknownExt = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A5",
                displayName = "mystery.bin",
                mimeType = "  ",
                durationMs = 10_000L,
            ),
        )
        assertEquals(MwStatus.ERR_FORMAT_CORRUPT, (blankMimeUnknownExt as ImportValidationResult.Rejected).statusCode)

        val blankMimeKnownExt = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A6",
                displayName = "voice_memo.M4A",
                mimeType = null,
                durationMs = 10_000L,
            ),
        )
        assertTrue(blankMimeKnownExt is ImportValidationResult.Valid)

        val oggOk = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A7",
                displayName = "track.ogg",
                mimeType = "application/ogg",
                durationMs = 10_000L,
            ),
        )
        assertTrue(oggOk is ImportValidationResult.Valid)

        val zeroDur = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A8",
                displayName = "empty.wav",
                mimeType = "audio/wav",
                durationMs = 0L,
            ),
        )
        assertEquals(MwStatus.ERR_FORMAT_CORRUPT, (zeroDur as ImportValidationResult.Rejected).statusCode)
    }

    @Test
    fun validatorStripsBidiAndControlCharsCollapsesWhitespaceAndClampsTitle() {
        val trickyName = "\u202Egp3.\t\nMy\u200B   Awesome\u0000  Song\u202C.mp3"
        val res = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A9",
                displayName = trickyName,
                mimeType = "audio/mpeg",
                durationMs = 30_000L,
            ),
        )
        assertTrue(res is ImportValidationResult.Valid)
        val sanitized = (res as ImportValidationResult.Valid).sanitizedTitle
        assertFalse(sanitized.contains('\u202E'))
        assertFalse(sanitized.contains('\u202C'))
        assertFalse(sanitized.contains('\u200B'))
        assertFalse(sanitized.contains('\u0000'))
        assertEquals("gp3. My Awesome Song", sanitized)

        val longName = "a".repeat(200) + ".wav"
        val longRes = KaraokeImportValidator.validate(
            SafAudioMetadata(
                uri = "content://com.android.providers.media.documents/document/audio%3A10",
                displayName = longName,
                mimeType = "audio/wav",
                durationMs = 30_000L,
            ),
        )
        assertTrue(longRes is ImportValidationResult.Valid)
        assertEquals(120, (longRes as ImportValidationResult.Valid).sanitizedTitle.length)
    }

    @Test
    fun validatorFormatsDurationAndGeneratesDeterministicGeometricFallback() {
        assertEquals("0:00", KaraokeImportValidator.formatDurationMs(-500L))
        assertEquals("0:00", KaraokeImportValidator.formatDurationMs(0L))
        assertEquals("3:05", KaraokeImportValidator.formatDurationMs(185_000L))
        assertEquals("10:00", KaraokeImportValidator.formatDurationMs(600_000L))

        val specA1 = KaraokeImportValidator.geometricFallbackSpec("0123456789abcdef_240000")
        val specA2 = KaraokeImportValidator.geometricFallbackSpec("0123456789abcdef_240000")
        assertEquals(specA1, specA2)
        assertTrue(specA1.accentVariant in 0..3)
    }

    @Test
    fun deleteTempFilesAndDeleteSeparatedAudioOperateStrictlyIndependently() {
        val root = tempFolder.newFolder("cache_sep")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(leaseManager)
        val controller = CacheMaintenanceController(layout, leaseManager, lruManager)

        // Create temp files: one inactive staging job, one active staging job, one deleting orphan.
        val inactiveStaging = File(layout.stagingDir, "job_old").apply { mkdirs() }
        val inactiveTempFile = File(inactiveStaging, "vocals_44k.f32").apply { writeBytes(ByteArray(1_000)) }
        val activeStaging = File(layout.stagingDir, "job_active").apply { mkdirs() }
        val activeTempFile = File(activeStaging, "vocals_44k.f32").apply { writeBytes(ByteArray(500)) }
        val orphanFile = File(layout.deletingDir, "orphan.del").apply { parentFile?.mkdirs(); writeBytes(ByteArray(300)) }

        // Create two separated songs: songFree (unleased) and songLeased (leased).
        val songFree = "1111111111111111_1000"
        val songLeased = "2222222222222222_1000"

        val freeInst = layout.songInstFile(songFree).apply { parentFile?.mkdirs(); writeBytes(ByteArray(2_000)) }
        val freeVocal = layout.songRefVocalFile(songFree).apply { writeBytes(ByteArray(1_500)) }
        val freeFeat = layout.songRefFeaturesFile(songFree).apply { writeBytes(ByteArray(400)) }
        val freeCover = layout.songCoverFile(songFree).apply { writeBytes(ByteArray(200)) }
        val freeMeta = layout.songMetaFile(songFree).apply { writeText("{\"song_id\":\"$songFree\"}") }
        val freeSummary = File(layout.songDir(songFree), "take_summary.json").apply { writeText("{}") }

        val leasedInst = layout.songInstFile(songLeased).apply { parentFile?.mkdirs(); writeBytes(ByteArray(3_000)) }
        val leasedMeta = layout.songMetaFile(songLeased).apply { writeText("{\"song_id\":\"$songLeased\"}") }

        lruManager.upsert(
            LruEntry(
                key = "song:$songFree",
                kind = LruItemKind.SONG_LARGE_SET,
                songId = songFree,
                takeId = null,
                sizeBytes = 3_900L,
                lastAccessedUtcMs = 100L,
                isPinned = false,
                targetFiles = listOf(freeInst, freeVocal, freeFeat),
            ),
        )

        val initialUsage = controller.computeUsage()
        assertEquals(1_800L, initialUsage.tempFilesBytes)
        // cover.webp is excluded from separatedAudioBytes per DD-5 §7.3.
        assertEquals(6_900L, initialUsage.separatedAudioBytes)
        assertEquals(8_700L, initialUsage.usedCacheBytes)

        // 1. Delete TEMP_FILES only -> inactive staging + orphan removed; active staging & ALL separated songs intact.
        val tempRes = controller.deleteTempFiles(activeStagingDirNames = setOf("job_active"))
        assertFalse(inactiveTempFile.exists())
        assertFalse(orphanFile.exists())
        assertTrue("Active staging dir must be preserved", activeTempFile.exists())
        assertTrue("Separated inst.pcm must remain untouched", freeInst.exists())
        assertTrue("Separated ref_vocal.pcm must remain untouched", freeVocal.exists())
        assertTrue("Separated ref_features.bin must remain untouched", freeFeat.exists())
        assertTrue("Separated cover.webp must remain untouched", freeCover.exists())
        assertTrue(freeMeta.exists())
        assertTrue(freeSummary.exists())
        assertEquals(1_300L, tempRes.bytesFreed)
        assertEquals(0, tempRes.failedCount)

        // 2. Delete SEPARATED_AUDIO while songLeased is leased -> songFree audio deleted, cover.webp/meta.json/
        //    take_summary.json preserved, songLeased skipped, active staging temp file remain intact.
        val lease = leaseManager.acquire(ActiveTakeLeaseManager.songKey(songLeased))
        assertNotNull(lease)
        val sepRes = controller.deleteSeparatedAudio()
        lease!!.close()

        assertFalse(freeInst.exists())
        assertFalse(freeVocal.exists())
        assertFalse(freeFeat.exists())
        assertTrue("cover.webp must be preserved by deleteSeparatedAudio", freeCover.exists())
        assertTrue("meta.json must be preserved", freeMeta.exists())
        assertTrue("take_summary.json must be preserved", freeSummary.exists())
        assertTrue("Leased song audio must not be deleted", leasedInst.exists())
        assertTrue(leasedMeta.exists())
        assertTrue("Temp staging file must not be touched by deleteSeparatedAudio", activeTempFile.exists())
        assertEquals(listOf(songLeased), sepRes.skippedLeasedSongIds)
        assertEquals(3, sepRes.deletedFiles)
        assertEquals(3_900L, sepRes.bytesFreed)
        assertEquals(0, sepRes.failedCount)
        assertEquals(0L, lruManager.totalBytes())
    }

    @Test
    fun deleteTempFilesPreservesActiveAndValidCheckpointsWhileDeletingExpiredAndTmp() {
        val root = tempFolder.newFolder("cache_checkpoints")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val controller = CacheMaintenanceController(layout, leaseManager)
        val nowMs = System.currentTimeMillis()

        // Active staging dir (no checkpoint, still preserved).
        val activeDir = File(layout.stagingDir, "job_active").apply { mkdirs() }
        val activeFile = File(activeDir, "work.f32").apply { writeBytes(ByteArray(128)) }

        // Paused valid checkpoint dir (< 7 days old) with a leftover out/*.tmp file.
        val validDir = File(layout.stagingDir, "job_paused").apply { mkdirs() }
        val validCheckpoint = File(validDir, MiswolfStorageLayout.CHECKPOINT_JSON_FILE)
            .apply { writeText("{\"step\":3}") }
        val validData = File(validDir, "partial.f32").apply { writeBytes(ByteArray(256)) }
        val validOutTmp = File(File(validDir, MiswolfStorageLayout.OUT_DIR_NAME), "chunk.tmp")
            .apply { parentFile?.mkdirs(); writeBytes(ByteArray(64)) }

        // Expired checkpoint dir (> 7 days old).
        val expiredDir = File(layout.stagingDir, "job_expired").apply { mkdirs() }
        val expiredCheckpoint = File(expiredDir, MiswolfStorageLayout.CHECKPOINT_JSON_FILE)
            .apply { writeText("{\"step\":1}") }
        val expiredData = File(expiredDir, "stale.f32").apply { writeBytes(ByteArray(512)) }
        expiredDir.setLastModified(nowMs - MiswolfStorageLayout.ORPHAN_TTL_MS - 60_000L)

        // Orphan dir without checkpoint.
        val orphanDir = File(layout.stagingDir, "job_orphan").apply { mkdirs() }
        val orphanData = File(orphanDir, "junk.bin").apply { writeBytes(ByteArray(100)) }

        val res = controller.deleteTempFiles(activeStagingDirNames = setOf("job_active"))
        assertTrue(activeFile.exists())
        assertTrue(validCheckpoint.exists())
        assertTrue(validData.exists())
        assertFalse("Leftover .tmp inside valid checkpoint out/ should be deleted", validOutTmp.exists())
        assertFalse(expiredCheckpoint.exists())
        assertFalse(expiredData.exists())
        assertFalse(orphanData.exists())
        assertEquals(0, res.failedCount)
        assertTrue(res.bytesFreed >= 64L + 512L + 100L)

        // With forceDeleteValidCheckpoints = true, paused dir is deleted while active dir remains.
        val forceRes = controller.deleteTempFiles(
            activeStagingDirNames = setOf("job_active"),
            forceDeleteValidCheckpoints = true,
        )
        assertTrue(activeFile.exists())
        assertFalse(validCheckpoint.exists())
        assertFalse(validData.exists())
        assertEquals(0, forceRes.failedCount)
    }

    @Test
    fun concurrentDeleteTempFilesAndTwoPhaseDeleteHaveNoRaces() {
        val root = tempFolder.newFolder("concurrent_del")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val controller = CacheMaintenanceController(layout, leaseManager)

        val iterations = 40
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(2)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val executor = Executors.newFixedThreadPool(2)

        try {
            executor.execute {
                try {
                    startLatch.await()
                    for (i in 0 until iterations) {
                        val songId = "song_$i"
                        val file = layout.songInstFile(songId).apply {
                            parentFile?.mkdirs()
                            writeBytes(ByteArray(256))
                        }
                        val result = leaseManager.twoPhaseDelete(ActiveTakeLeaseManager.songKey(songId), file)
                        if (result !is com.miswolf.app.storage.TwoPhaseDeleteResult.Deleted) {
                            throw AssertionError("Unexpected twoPhaseDelete result for $songId: $result")
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    doneLatch.countDown()
                }
            }

            executor.execute {
                try {
                    startLatch.await()
                    for (i in 0 until iterations) {
                        val orphan = File(layout.stagingDir, "tmp_$i/a.tmp").apply {
                            parentFile?.mkdirs()
                            writeBytes(ByteArray(64))
                        }
                        controller.deleteTempFiles()
                        assertFalse(orphan.exists())
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    doneLatch.countDown()
                }
            }

            startLatch.countDown()
            assertTrue("Concurrent delete test timed out", doneLatch.await(15, TimeUnit.SECONDS))
            assertTrue("Unexpected errors: $errors", errors.isEmpty())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentPreferencesStoreSavesProduceValidJsonWithoutTempCollisions() {
        val dir = tempFolder.newFolder("concurrent_prefs")
        val prefsFile = File(dir, "app_settings.json")
        val store = JsonFileAppPreferencesStore(prefsFile)
        val threads = 6
        val writesPerThread = 20
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val executor = Executors.newFixedThreadPool(threads)

        try {
            for (t in 0 until threads) {
                executor.execute {
                    try {
                        startLatch.await()
                        for (i in 0 until writesPerThread) {
                            val model = if ((t + i) % 2 == 0) {
                                AppSettingsSnapshot.MODEL_UMXHQ
                            } else {
                                AppSettingsSnapshot.MODEL_HTDEMUCS
                            }
                            val limit = if ((t + i) % 2 == 0) {
                                AppSettingsSnapshot.CACHE_LIMIT_512_MIB
                            } else {
                                AppSettingsSnapshot.CACHE_LIMIT_1024_MIB
                            }
                            store.save(AppSettingsSnapshot(model, limit))
                        }
                    } catch (err: Throwable) {
                        errors.add(err)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }

            startLatch.countDown()
            assertTrue("Concurrent prefs test timed out", doneLatch.await(15, TimeUnit.SECONDS))
            assertTrue("Unexpected errors: $errors", errors.isEmpty())

            val loaded = store.load()
            assertTrue(loaded.selectedModelId in setOf("umxhq", "htdemucs"))
            assertTrue(loaded.cacheLimitMib in setOf(512, 1024))
            val leftoverTmp = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("Expected no leftover .tmp files, found $leftoverTmp", leftoverTmp.isEmpty())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun preferencesStoreRoundTripsAndFallsBackOnCorruptJson() {
        val prefsFile = File(tempFolder.newFolder("prefs"), "app_settings.json")
        val store = JsonFileAppPreferencesStore(prefsFile)
        assertEquals(AppSettingsSnapshot("umxhq", 512), store.load())

        store.save(AppSettingsSnapshot("htdemucs", 1024))
        assertEquals(AppSettingsSnapshot("htdemucs", 1024), store.load())

        prefsFile.writeText("{corrupt json")
        assertEquals(AppSettingsSnapshot("umxhq", 512), store.load())
    }

    @Test
    fun karaokeStateControllerRejectsOverTenMinAndBlocksSevereThermalResume() = runBlocking {
        var startedTitle: String? = null
        val miniBarActions = mutableListOf<SeparationMiniBarAction>()
        val tooLongUri = "content://com.android.providers.media.documents/document/audio%3A101"
        val okUri = "content://com.android.providers.media.documents/document/audio%3A102"
        val controller = KaraokeStateController(
            metadataResolver = { uri ->
                when (uri) {
                    tooLongUri -> SafAudioMetadata(uri, "epic.mp3", "audio/mpeg", 601_000L)
                    okUri -> SafAudioMetadata(uri, "my_track.wav", "audio/wav", 210_000L)
                    else -> null
                }
            },
            onStartSeparation = { _, title -> startedTitle = title },
            onMiniBarAction = { miniBarActions.add(it) },
        )

        controller.onEvent(KaraokeUiEvent.ClickAddSong)
        assertEquals(UiEffect.LaunchSafAudioPicker, controller.effects.first())

        // > 10 min rejected with explicit importError
        controller.onEvent(KaraokeUiEvent.OnSafUriSelected(tooLongUri))
        assertNotNull(controller.uiState.value.importError)
        assertTrue(controller.uiState.value.importError!!.contains("10分"))
        assertNull(startedTitle)

        controller.onEvent(KaraokeUiEvent.DismissImportError)
        assertNull(controller.uiState.value.importError)

        // Valid URI starts separation
        controller.onEvent(KaraokeUiEvent.OnSafUriSelected(okUri))
        assertNull(controller.uiState.value.importError)
        assertEquals("my_track", startedTitle)

        // ClickSong navigates to SingRoute(KARAOKE, songId)
        controller.onEvent(KaraokeUiEvent.ClickSong("song_123"))
        assertEquals(
            UiEffect.NavigateTo(SingRoute(mode = SingMode.KARAOKE, songId = "song_123")),
            controller.effects.first(),
        )

        // MiniBar RESUME blocked when thermal SEVERE
        controller.updateSeparationBanner(
            SeparationBannerState(
                jobId = 1L,
                title = "my_track",
                progressPct = 40,
                isPaused = true,
                isThermalWaiting = true,
                thermalLevel = ThermalLevel.SEVERE,
            ),
        )
        controller.onEvent(KaraokeUiEvent.MiniBarAction(SeparationMiniBarAction.RESUME))
        assertTrue(miniBarActions.isEmpty())
        val snackbar = controller.effects.first()
        assertTrue(snackbar is UiEffect.ShowSnackbar)

        // CANCEL is always allowed
        controller.onEvent(KaraokeUiEvent.MiniBarAction(SeparationMiniBarAction.CANCEL))
        assertEquals(listOf(SeparationMiniBarAction.CANCEL), miniBarActions)
    }

    @Test
    fun settingsStateControllerNormalizesAndPersistsHtdemucsWhenUnavailable() {
        val root = tempFolder.newFolder("settings_norm")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val prefsStore = JsonFileAppPreferencesStore(File(root, "settings.json"))
        prefsStore.save(AppSettingsSnapshot("htdemucs", 1024))
        val maintenance = CacheMaintenanceController(layout, leaseManager, null, prefsStore)

        val ctrl = SettingsStateController(maintenance, isHtDemucsAvailable = false)
        assertEquals("umxhq", ctrl.uiState.value.selectedModelId)
        assertEquals(1024, ctrl.uiState.value.cacheLimitMib)
        assertEquals("umxhq", prefsStore.load().selectedModelId)
        assertEquals(1024, prefsStore.load().cacheLimitMib)
    }

    @Test
    fun settingsStateControllerDoesNotMutateUiOnSaveFailure() = runBlocking {
        val root = tempFolder.newFolder("settings_fail")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val failingStore = object : com.miswolf.app.storage.AppPreferencesStore {
            override fun load(): AppSettingsSnapshot = AppSettingsSnapshot("umxhq", 512)
            override fun save(settings: AppSettingsSnapshot) {
                throw IOException("disk full")
            }
        }
        val maintenance = CacheMaintenanceController(layout, leaseManager, null, failingStore)
        val ctrl = SettingsStateController(maintenance, isHtDemucsAvailable = true)

        ctrl.onEvent(SettingsUiEvent.SelectModel("htdemucs"))
        assertEquals("umxhq", ctrl.uiState.value.selectedModelId)
        assertTrue(ctrl.effects.first() is UiEffect.ShowSnackbar)

        ctrl.onEvent(SettingsUiEvent.SelectCacheLimit(1024))
        assertEquals(512, ctrl.uiState.value.cacheLimitMib)
        assertTrue(ctrl.effects.first() is UiEffect.ShowSnackbar)
    }

    @Test
    fun settingsStateControllerIgnoresDismissWhileDeletingAndSerializesWithScope() = runBlocking {
        val root = tempFolder.newFolder("settings_async")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val prefsStore = JsonFileAppPreferencesStore(File(root, "settings.json"))
        val maintenance = CacheMaintenanceController(layout, leaseManager, null, prefsStore)

        val activeDir = File(layout.stagingDir, "active_job/work.f32").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(128))
        }
        val oldDir = File(layout.stagingDir, "old_job/tmp.f32").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(256))
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ctrl = SettingsStateController(
                maintenance = maintenance,
                isHtDemucsAvailable = true,
                activeStagingDirsProvider = { setOf("active_job") },
                scope = scope,
                ioDispatcher = Dispatchers.IO,
            )

            ctrl.onEvent(SettingsUiEvent.SelectModel("htdemucs"))
            ctrl.onEvent(SettingsUiEvent.SelectCacheLimit(1024))
            ctrl.onEvent(SettingsUiEvent.RequestDelete(DeleteTarget.TEMP_FILES))
            ctrl.onEvent(SettingsUiEvent.ConfirmDelete)
            ctrl.onEvent(SettingsUiEvent.DismissDelete)

            val effect = withTimeout(5_000L) { ctrl.effects.first() }
            assertTrue(effect is UiEffect.ShowSnackbar)
            assertEquals("htdemucs", ctrl.uiState.value.selectedModelId)
            assertEquals(1024, ctrl.uiState.value.cacheLimitMib)
            assertFalse(ctrl.uiState.value.isDeleting)
            assertNull(ctrl.uiState.value.pendingDeleteTarget)
            assertTrue("Active staging dir must be preserved via provider", activeDir.exists())
            assertFalse("Old staging dir must be deleted", oldDir.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settingsStateControllerEnforcesRamGateCacheLimitAndSeparatedDelete() = runBlocking {
        val root = tempFolder.newFolder("settings_ctrl")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(leaseManager)
        val prefsStore = JsonFileAppPreferencesStore(File(root, "settings.json"))
        val maintenance = CacheMaintenanceController(layout, leaseManager, lruManager, prefsStore)

        // Seed 1 temp file and 1 separated song file.
        val stagingFile = File(layout.stagingDir, "old_job/tmp.f32").apply { parentFile?.mkdirs(); writeBytes(ByteArray(2048)) }
        val instFile = layout.songInstFile("aaaa1111bbbb2222_1000").apply { parentFile?.mkdirs(); writeBytes(ByteArray(4096)) }

        // On 4GB device (isHtDemucsAvailable = false), selecting htdemucs is rejected.
        val ctrl4gb = SettingsStateController(maintenance, isHtDemucsAvailable = false)
        assertEquals("umxhq", ctrl4gb.uiState.value.selectedModelId)
        assertEquals(2048L, ctrl4gb.uiState.value.tempFilesBytes)
        assertEquals(4096L, ctrl4gb.uiState.value.separatedAudioBytes)

        ctrl4gb.onEvent(SettingsUiEvent.SelectModel("htdemucs"))
        assertEquals("umxhq", ctrl4gb.uiState.value.selectedModelId)
        assertTrue(ctrl4gb.effects.first() is UiEffect.ShowSnackbar)

        // Select cache limit 1024 MiB -> persisted & synced.
        ctrl4gb.onEvent(SettingsUiEvent.SelectCacheLimit(1024))
        assertEquals(1024, ctrl4gb.uiState.value.cacheLimitMib)
        assertEquals(1024, prefsStore.load().cacheLimitMib)

        // Request & confirm TEMP_FILES deletion -> only stagingFile removed, instFile preserved.
        ctrl4gb.onEvent(SettingsUiEvent.RequestDelete(DeleteTarget.TEMP_FILES))
        assertEquals(DeleteTarget.TEMP_FILES, ctrl4gb.uiState.value.pendingDeleteTarget)
        ctrl4gb.onEvent(SettingsUiEvent.ConfirmDelete)
        assertNull(ctrl4gb.uiState.value.pendingDeleteTarget)
        assertFalse(stagingFile.exists())
        assertTrue(instFile.exists())
        assertEquals(0L, ctrl4gb.uiState.value.tempFilesBytes)
        assertEquals(4096L, ctrl4gb.uiState.value.separatedAudioBytes)
        assertTrue(ctrl4gb.effects.first() is UiEffect.ShowSnackbar)

        // On 6GB+ device (isHtDemucsAvailable = true), htdemucs can be selected.
        val ctrl6gb = SettingsStateController(maintenance, isHtDemucsAvailable = true)
        ctrl6gb.onEvent(SettingsUiEvent.SelectModel("htdemucs"))
        assertEquals("htdemucs", ctrl6gb.uiState.value.selectedModelId)
        assertEquals("htdemucs", prefsStore.load().selectedModelId)
    }
}
