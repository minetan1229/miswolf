package com.miswolf.app.storage

import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.domain.contracts.ReferenceData
import com.miswolf.domain.contracts.SongMetaDto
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ActiveTakeLeaseLruTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun concurrentAcquireAndTwoPhaseDeleteHaveZeroToctou() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("lease_race"))
        val manager = ActiveTakeLeaseManager(layout)
        val songId = "aaaaaaaaaaaaaaaa_10000"
        val songKey = ActiveTakeLeaseManager.songKey(songId)
        val target = layout.songDir(songId).apply { mkdirs() }
        File(target, "inst.pcm").writeBytes(ByteArray(128))

        // Deterministic lease blocks deletion.
        val token = manager.acquire(songKey)
        assertNotNull(token)
        assertEquals(TwoPhaseDeleteResult.InUse, manager.twoPhaseDelete(songKey, target))
        assertTrue(target.exists())
        token!!.close()

        // Concurrent stress across multiple iterations: never delete while a lease is held.
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(50) { i ->
                val key = ActiveTakeLeaseManager.songKey("race_$i")
                val dir = layout.songDir("race_$i").apply { mkdirs() }
                File(dir, "inst.pcm").writeBytes(ByteArray(64))

                val start = CountDownLatch(1)
                val done = CountDownLatch(2)
                val violation = AtomicBoolean(false)

                pool.submit {
                    start.await()
                    val t = manager.acquire(key)
                    if (t != null) {
                        try {
                            if (manager.isDeleting(key)) {
                                violation.set(true)
                            }
                            if (dir.exists()) {
                                val data = File(dir, "inst.pcm").readBytes()
                                Thread.yield()
                                // While lease is held, directory must not vanish or enter deleting state.
                                if (data.size != 64 || !dir.exists() || manager.isDeleting(key)) {
                                    violation.set(true)
                                }
                            }
                        } finally {
                            t.close()
                        }
                    }
                    done.countDown()
                }
                pool.submit {
                    start.await()
                    val res = manager.twoPhaseDelete(key, dir)
                    if (res is TwoPhaseDeleteResult.Deleted && dir.exists()) {
                        violation.set(true)
                    }
                    done.countDown()
                }
                start.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertFalse("TOCTOU violation observed on iteration $i", violation.get())
                assertEquals(0, manager.activeRefCount(key))
                assertFalse(manager.isDeleting(key))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun leaseTokenDoubleCloseIsIdempotentAndSongAndTakeLeaseIsSafe() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("lease_idempotent"))
        val manager = ActiveTakeLeaseManager(layout)
        val songId = "bbbbbbbbbbbbbbbb_5000"
        val takeId = "take_1"
        val songKey = ActiveTakeLeaseManager.songKey(songId)
        val takeKey = ActiveTakeLeaseManager.takeKey(takeId)

        val tokenA = manager.acquire(songKey)!!
        val tokenB = manager.acquire(songKey)!!
        assertEquals(2, manager.activeRefCount(songKey))

        // Closing tokenA twice must only decrement once.
        tokenA.close()
        tokenA.close()
        assertEquals(1, manager.activeRefCount(songKey))

        tokenB.close()
        tokenB.close()
        assertEquals(0, manager.activeRefCount(songKey))

        val combined = manager.acquireSongAndTake(songId, takeId)
        assertNotNull(combined)
        assertEquals(1, manager.activeRefCount(songKey))
        assertEquals(1, manager.activeRefCount(takeKey))
        combined!!.close()
        combined.close()
        assertEquals(0, manager.activeRefCount(songKey))
        assertEquals(0, manager.activeRefCount(takeKey))
    }

    @Test
    fun lruEvictionFollowsDd5PriorityAndProtectsPinnedAndMetadata() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("lru_priority"))
        val leaseManager = ActiveTakeLeaseManager(layout)
        val mib = 1024L * 1024L
        val lru = StorageLruManager(leaseManager, maxBytes = StorageLruManager.DEFAULT_MAX_BYTES)

        val songA = "1111111111111111_1000"
        val songB = "2222222222222222_1000"

        // Permanent metadata files must be rejected by upsert().
        val metaFile = layout.songMetaFile(songA).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val summaryFile = layout.takeSummaryFile(songA, "t_meta").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        assertThrowsIllegalArg {
            lru.upsert(
                LruEntry("meta:$songA", LruItemKind.SONG_LARGE_SET, songA, null, 1L, 1L, false, listOf(metaFile)),
            )
        }
        assertThrowsIllegalArg {
            lru.upsert(
                LruEntry("summary:$songA", LruItemKind.USER_PCM, songA, "t_meta", 1L, 1L, false, listOf(summaryFile)),
            )
        }

        // Karaoke songA has 12 unpinned takes (10 MiB each) -> Step 1 must evict oldest 2 (t0, t1).
        for (i in 0 until 12) {
            val takeId = "kara_$i"
            val pcm = layout.takeUserPcmFile(songA, takeId).apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(i.toByte()))
            }
            lru.upsert(
                LruEntry(
                    key = "user:$takeId",
                    kind = LruItemKind.USER_PCM,
                    songId = songA,
                    takeId = takeId,
                    sizeBytes = 10L * mib,
                    lastAccessedUtcMs = 1_000L + i,
                    isPinned = false,
                    targetFiles = listOf(pcm),
                ),
            )
        }

        // _solo has 12 unpinned takes (20 MiB each = 240 MiB); exempt from Step 1 per-song 10-take cap.
        for (i in 0 until 12) {
            val takeId = "solo_$i"
            val pcm = layout.soloTakeUserPcmFile(takeId).apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(i.toByte()))
            }
            lru.upsert(
                LruEntry(
                    key = "user:$takeId",
                    kind = LruItemKind.USER_PCM,
                    songId = MiswolfStorageLayout.SOLO_DIR_NAME,
                    takeId = takeId,
                    sizeBytes = 20L * mib,
                    lastAccessedUtcMs = 2_000L + i,
                    isPinned = false,
                    targetFiles = listOf(pcm),
                ),
            )
        }

        // Pinned user.pcm must never be evicted even though it's the oldest.
        val pinnedPcm = layout.takeUserPcmFile(songA, "pinned_1").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(9))
        }
        lru.upsert(
            LruEntry(
                key = "user:pinned_1",
                kind = LruItemKind.USER_PCM,
                songId = songA,
                takeId = "pinned_1",
                sizeBytes = 50L * mib,
                lastAccessedUtcMs = 1L,
                isPinned = true,
                targetFiles = listOf(pinnedPcm),
            ),
        )

        // Add large song sets to push total over 512 MiB:
        // After Step 1 removes 2 karaoke takes (20 MiB), remaining = 100 + 240 + 50 + 200 = 590 MiB > 512 MiB.
        val instA = layout.songInstFile(songA).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) }
        val instB = layout.songInstFile(songB).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(2)) }
        lru.upsert(
            LruEntry(
                key = "song:$songA",
                kind = LruItemKind.SONG_LARGE_SET,
                songId = songA,
                takeId = null,
                sizeBytes = 100L * mib,
                lastAccessedUtcMs = 100L,
                isPinned = false,
                targetFiles = listOf(instA),
            ),
        )
        lru.upsert(
            LruEntry(
                key = "song:$songB",
                kind = LruItemKind.SONG_LARGE_SET,
                songId = songB,
                takeId = null,
                sizeBytes = 100L * mib,
                lastAccessedUtcMs = 500L,
                isPinned = false,
                targetFiles = listOf(instB),
            ),
        )

        val report = lru.enforceBudget()
        // Step 1 evicted oldest 2 karaoke takes first.
        assertEquals("user:kara_0", report.evictedKeys[0])
        assertEquals("user:kara_1", report.evictedKeys[1])
        // Step 2 evicted remaining oldest unpinned user.pcm before touching SONG_LARGE_SET.
        assertTrue(report.remainingBytes <= StorageLruManager.DEFAULT_MAX_BYTES)
        assertTrue("song:$songA should remain intact while user.pcm suffices", instA.exists())
        assertTrue("song:$songB should remain intact", instB.exists())
        assertTrue("pinned user.pcm must be preserved", pinnedPcm.exists())
        assertTrue("meta.json must be preserved", metaFile.exists())
        assertTrue("take_summary.json must be preserved", summaryFile.exists())
    }

    @Test
    fun lruFallsBackToSongLargeSetWhenUserPcmCannotMeetBudget() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("lru_song_fallback"))
        val leaseManager = ActiveTakeLeaseManager(layout)
        val mib = 1024L * 1024L
        val lru = StorageLruManager(leaseManager, maxBytes = StorageLruManager.DEFAULT_MAX_BYTES)

        val songOld = "3333333333333333_1000"
        val songNew = "4444444444444444_1000"
        val instOld = layout.songInstFile(songOld).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) }
        val instNew = layout.songInstFile(songNew).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(2)) }

        lru.upsert(
            LruEntry("song:$songOld", LruItemKind.SONG_LARGE_SET, songOld, null, 300L * mib, 100L, false, listOf(instOld)),
        )
        lru.upsert(
            LruEntry("song:$songNew", LruItemKind.SONG_LARGE_SET, songNew, null, 300L * mib, 200L, false, listOf(instNew)),
        )

        val report = lru.enforceBudget()
        assertEquals(listOf("song:$songOld"), report.evictedKeys)
        assertFalse(instOld.exists())
        assertTrue(instNew.exists())
        assertEquals(300L * mib, report.remainingBytes)
    }

    @Test
    fun refFeaturesRegeneratorHoldsLeaseAtomicallyAndFallsBackWhenRefVocalAbsent() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("ref_regen"))
        val leaseManager = ActiveTakeLeaseManager(layout)
        val songId = "5555555555555555_4000"
        val songKey = ActiveTakeLeaseManager.songKey(songId)
        val meta = SongMetaDto(
            schemaVersion = 1,
            songId = songId,
            sourceType = 2,
            modelId = "htdemucs",
            totalSamples48k = 192_000L,
            durationMs = 4_000L,
            inputSha256 = "5".repeat(64),
        )

        val buildCalls = AtomicInteger(0)
        var deleteStatusDuringBuild: TwoPhaseDeleteResult? = null
        val engine = FakeRefEngineGateway { outBinPath ->
            buildCalls.incrementAndGet()
            // Verify ActiveTakeLease(song_id) is actually held during regeneration.
            deleteStatusDuringBuild = leaseManager.twoPhaseDelete(songKey, layout.songDir(songId))
            File(outBinPath).writeBytes(byteArrayOf(10, 20, 30, 40))
            MwStatus.OK
        }
        val regenerator = RefFeaturesRegenerator(layout, leaseManager, engine)

        assertTrue(regenerator.shouldRegenerate(MwStatus.ERR_CRC_MISMATCH))
        assertTrue(regenerator.shouldRegenerate(MwStatus.ERR_VERSION_MISMATCH))
        assertTrue(regenerator.shouldRegenerate(MwStatus.ERR_NON_FINITE_DETECTED))
        assertTrue(regenerator.shouldRegenerate(MwStatus.ERR_FORMAT_CORRUPT))
        assertTrue(regenerator.shouldRegenerate(MwStatus.OK, expectedSourceType = 2, actualSourceType = 1))
        assertFalse(regenerator.shouldRegenerate(MwStatus.OK, expectedSourceType = 2, actualSourceType = 2))

        // Absent ref_vocal.pcm -> FallbackAbsent.
        layout.songDir(songId).mkdirs()
        val absentResult = regenerator.regenerate(meta, takeStartMediaFrame = 120L)
        assertTrue(absentResult is RefFeaturesResult.FallbackAbsent)
        assertEquals(ReferenceData.Absent, (absentResult as RefFeaturesResult.FallbackAbsent).referenceData)
        assertEquals(0, buildCalls.get())

        // Present ref_vocal.pcm -> atomic regenerate while holding lease.
        layout.songRefVocalFile(songId).writeBytes(byteArrayOf(1, 2, 3, 4))
        val regenResult = regenerator.regenerate(meta, takeStartMediaFrame = 240L)
        assertTrue(regenResult is RefFeaturesResult.Regenerated)
        val regenerated = regenResult as RefFeaturesResult.Regenerated
        assertEquals(ReferenceData.Present(songId, 240L), regenerated.referenceData)
        assertEquals(TwoPhaseDeleteResult.InUse, deleteStatusDuringBuild)
        assertEquals(0, leaseManager.activeRefCount(songKey))
        assertTrue(regenerated.outputFile.exists())
        assertEquals(4L, regenerated.outputFile.length())
        assertFalse(File(layout.songDir(songId), "ref_features.bin.tmp").exists())
    }

    @Test
    fun storageLayoutComputeSongIdAndRequiredAvailableBytesMatchSpec() {
        val sha = "0123456789abcdef" + "f".repeat(48)
        assertEquals("0123456789abcdef_2000", MiswolfStorageLayout.computeSongId(sha, 96_000L))
        assertEquals("0123456789abcdef_2000", MiswolfStorageLayout.computeSongId(sha, 96_047L))

        val margin = 128L * 1024L * 1024L
        val expectedUmx = kotlin.math.ceil(100.0 * 44_100.0 * 8.0 * 2.6).toLong() + margin
        val expectedDemucs = kotlin.math.ceil(100.0 * 44_100.0 * 8.0 * 3.6).toLong() + margin
        assertEquals(expectedUmx, MiswolfStorageLayout.requiredAvailableBytes(100.0, 1))
        assertEquals(expectedDemucs, MiswolfStorageLayout.requiredAvailableBytes(100.0, 2))
    }

    @Test
    fun jsonFileLruIndexStorePersistsRoundTripAndEvictsSongSetAtomically() {
        val root = tempFolder.newFolder("lru_persist")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val indexFile = File(root, "lru_index.json")
        val store = JsonFileLruIndexStore(indexFile)
        val mib = 1024L * 1024L

        val songId = "6666666666666666_3000"
        val instFile = layout.songInstFile(songId).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2)) }
        val refVocalFile = layout.songRefVocalFile(songId).apply { writeBytes(byteArrayOf(3, 4)) }
        val refFeaturesFile = layout.songRefFeaturesFile(songId).apply { writeBytes(byteArrayOf(5, 6)) }

        val lru1 = StorageLruManager(leaseManager, maxBytes = 100L * mib, indexStore = store)
        lru1.upsert(
            LruEntry(
                key = "song:$songId",
                kind = LruItemKind.SONG_LARGE_SET,
                songId = songId,
                takeId = null,
                sizeBytes = 150L * mib,
                lastAccessedUtcMs = 1000L,
                isPinned = false,
                targetFiles = listOf(instFile, refVocalFile, refFeaturesFile),
            ),
        )
        assertTrue("Index file should be persisted", indexFile.isFile)

        // Reload in a fresh manager instance and verify round-trip + atomic multi-file eviction.
        val lru2 = StorageLruManager(leaseManager, maxBytes = 100L * mib, indexStore = store)
        assertEquals(150L * mib, lru2.totalBytes())

        // While leased, none of the files in the set should be deleted.
        val lease = leaseManager.acquire(ActiveTakeLeaseManager.songKey(songId))
        assertNotNull(lease)
        val blockedReport = lru2.enforceBudget()
        assertTrue(blockedReport.evictedKeys.isEmpty())
        assertEquals(listOf("song:$songId"), blockedReport.skippedLeasedKeys)
        assertTrue(instFile.exists() && refVocalFile.exists() && refFeaturesFile.exists())
        lease!!.close()

        // Once released, all 3 large files are evicted together and index persists empty.
        val evictedReport = lru2.enforceBudget()
        assertEquals(listOf("song:$songId"), evictedReport.evictedKeys)
        assertFalse(instFile.exists())
        assertFalse(refVocalFile.exists())
        assertFalse(refFeaturesFile.exists())

        val lru3 = StorageLruManager(leaseManager, maxBytes = 100L * mib, indexStore = store)
        assertEquals(0L, lru3.totalBytes())
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    private class FakeRefEngineGateway(
        private val onBuildRef: (outBinPath: String) -> Int,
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
        ): Int = onBuildRef(outBinPath)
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
}
