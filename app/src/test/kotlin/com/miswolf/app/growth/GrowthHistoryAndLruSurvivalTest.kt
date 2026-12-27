package com.miswolf.app.growth

import com.miswolf.app.storage.ActiveTakeLeaseManager
import com.miswolf.app.storage.JsonFileLruIndexStore
import com.miswolf.app.storage.LruEntry
import com.miswolf.app.storage.LruItemKind
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.StorageLruManager
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.navigation.DiagnosisRoute
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.GrowthStateController
import com.miswolf.app.ui.state.GrowthUiEvent
import com.miswolf.app.ui.state.UiEffect
import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.ExpressionAdviceDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.FindingDto
import com.miswolf.domain.contracts.KaraokeMetricsDto
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SoloMetricsDto
import com.miswolf.domain.contracts.SourceSpanDto
import com.miswolf.domain.contracts.SuppressedNoteDto
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Status
import com.miswolf.domain.contracts.Tier0Warning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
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
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GrowthHistoryAndLruSurvivalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun roundTripSerializationPreservesAllFieldsAndBaselineSources() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("round_trip"))
        val repository = TakeSummaryRepository(layout)

        val songId = "aaaaaaaaaaaaaaaa_180000"
        val songDir = layout.songDir(songId).apply { mkdirs() }
        File(songDir, MiswolfStorageLayout.META_JSON_FILE)
            .writeText("""{"schema_version":1,"song_id":"$songId","title":"夜明けの歌"}""", Charsets.UTF_8)
        File(songDir, MiswolfStorageLayout.INST_PCM_FILE).writeBytes(ByteArray(128) { 1 })
        File(songDir, MiswolfStorageLayout.REF_VOCAL_PCM_FILE).writeBytes(ByteArray(128) { 2 })

        val karaokeSummary = DiagnosisSummaryDto(
            schemaVersion = 1,
            takeId = "kara_full_1",
            songId = songId,
            createdAtUtc = "2026-12-27T01:00:00Z",
            mode = SingingMode.KARAOKE,
            baselineSource = BaselineSource.CALIBRATED,
            tier0Status = Tier0Status.WARN,
            tier0RejectReason = null,
            tier0Warnings = listOf(Tier0Warning.SYS_HIGH_NOISE, Tier0Warning.SYS_BT_MIC),
            octaveShift = -1,
            takeStartMediaFrame = 48_000L,
            soloMetrics = SoloMetricsDto(
                voicedDurationMs = 24_500L,
                pitchStabilityScore = 81.25,
                dynamicsRangeDb = 16.5,
                snrDb = 22.0,
            ),
            karaokeMetrics = KaraokeMetricsDto(
                pitchMatchPct = 88.75,
                rhythmErrorMeanMs = -12.5,
                rhythmAbsErrorMeanMs = 24.0,
                rhythmErrorSdMs = 15.25,
                rhythmLagSaturated = true,
            ),
            priorityIssues = listOf(
                FindingDto(
                    ruleId = "PITCH_SHARP_CHORUS",
                    category = FindingCategory.PRIORITY,
                    tier = 1,
                    priority = 10,
                    isVocalSafetyLoad = true,
                    messageKey = "finding.pitch.sharp",
                    params = mapOf(
                        "cents" to ParamValue.Num(28.5),
                        "count" to ParamValue.IntVal(4L),
                        "section" to ParamValue.Str("chorus"),
                        "critical" to ParamValue.Bool(true),
                    ),
                    startMs = 45_000L,
                    endMs = 52_000L,
                    isSongWide = false,
                ),
            ),
            timbreOptions = listOf(
                FindingDto(
                    ruleId = "BREATHY_TONE",
                    category = FindingCategory.TIMBRE,
                    tier = 2,
                    priority = 5,
                    isVocalSafetyLoad = false,
                    messageKey = "finding.timbre.breathy",
                    params = mapOf("ratio" to ParamValue.Num(0.42)),
                    startMs = 0L,
                    endMs = 180_000L,
                    isSongWide = true,
                ),
            ),
            expressionAdvice = listOf(
                ExpressionAdviceDto(
                    ruleId = "VIBRATO_VARIATION",
                    category = FindingCategory.EXPRESSION_ADVICE,
                    tier = 3,
                    priority = 2,
                    isVocalSafetyLoad = false,
                    messageKey = "advice.vibrato.vary",
                    params = mapOf("rate_hz" to ParamValue.Num(5.4)),
                    sourceSpan = SourceSpanDto(
                        startMs = 60_000L,
                        endMs = 68_000L,
                        isSongWide = false,
                    ),
                ),
            ),
            suppressedNotes = listOf(
                SuppressedNoteDto(
                    ruleId = "SUPPRESSED_TEST",
                    messageKey = "note.suppressed",
                    params = mapOf("reason" to ParamValue.Str("tier0_warn")),
                ),
            ),
        )

        val soloSummary = DiagnosisSummaryDto(
            schemaVersion = 1,
            takeId = "solo_fallback_1",
            songId = null,
            createdAtUtc = "2026-12-27T02:00:00Z",
            mode = SingingMode.SOLO,
            baselineSource = BaselineSource.FALLBACK,
            tier0Status = Tier0Status.PASS,
            soloMetrics = SoloMetricsDto(
                voicedDurationMs = 10_000L,
                pitchStabilityScore = 76.0,
                dynamicsRangeDb = 11.0,
                snrDb = 26.5,
            ),
        )

        val soloAutoInferredReject = DiagnosisSummaryDto(
            schemaVersion = 1,
            takeId = "solo_auto_reject_1",
            songId = null,
            createdAtUtc = "2026-12-27T02:30:00Z",
            mode = SingingMode.SOLO,
            baselineSource = BaselineSource.AUTO_INFERRED,
            tier0Status = Tier0Status.REJECT,
            tier0RejectReason = Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA,
            tier0Warnings = listOf(Tier0Warning.SYS_FLOOR_CLAMP_WARN),
            soloMetrics = SoloMetricsDto(
                voicedDurationMs = 800L,
                pitchStabilityScore = 40.0,
                dynamicsRangeDb = 4.0,
                snrDb = 10.0,
            ),
        )

        repository.saveSummary(karaokeSummary)
        repository.saveSummary(soloSummary)
        repository.saveSummary(soloAutoInferredReject)

        val loadedKaraoke = repository.loadSummary("kara_full_1", SingMode.KARAOKE, songId)
        assertNotNull(loadedKaraoke)
        assertEquals(karaokeSummary, loadedKaraoke!!.summary)
        assertEquals(BaselineSource.CALIBRATED, loadedKaraoke.summary.baselineSource)
        assertEquals("夜明けの歌", loadedKaraoke.songTitle)
        assertFalse(loadedKaraoke.hasPcmAudio)
        assertTrue(loadedKaraoke.hasSongAudio)
        assertFalse(loadedKaraoke.isPinned)

        val loadedSolo = repository.loadSummary("solo_fallback_1", SingMode.SOLO, null)
        assertNotNull(loadedSolo)
        assertEquals(soloSummary, loadedSolo!!.summary)
        assertEquals(BaselineSource.FALLBACK, loadedSolo.summary.baselineSource)
        assertNull(loadedSolo.songTitle)
        assertFalse(loadedSolo.hasPcmAudio)
        assertFalse(loadedSolo.hasSongAudio)

        val loadedAutoReject = repository.loadSummary("solo_auto_reject_1", SingMode.SOLO, null)
        assertNotNull(loadedAutoReject)
        assertEquals(soloAutoInferredReject, loadedAutoReject!!.summary)
        assertEquals(BaselineSource.AUTO_INFERRED, loadedAutoReject.summary.baselineSource)
        assertEquals(Tier0RejectReason.SYS_INSUFFICIENT_VOICED_DATA, loadedAutoReject.summary.tier0RejectReason)
    }

    @Test
    fun summariesBaselineAndTrendSurviveLruEvictionOfUserPcm() {
        val root = tempFolder.newFolder("lru_survival")
        val layout = MiswolfStorageLayout(root)
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruStore = JsonFileLruIndexStore(File(layout.rootDir, "lru_index.json"))
        // Tight byte budget forces eviction of all unpinned user.pcm entries.
        val lruManager = StorageLruManager(
            leaseManager = leaseManager,
            maxBytes = 100L,
            indexStore = lruStore,
        )
        val repository = TakeSummaryRepository(layout, lruManager)

        val songId = "bbbbbbbbbbbbbbbb_120000"
        val songDir = layout.songDir(songId).apply { mkdirs() }
        File(songDir, MiswolfStorageLayout.META_JSON_FILE)
            .writeText("""{"schema_version":1,"song_id":"$songId","title":"青い空"}""", Charsets.UTF_8)

        val karaokeTakeId = "kara_evict_1"
        val karaokePcm = layout.takeUserPcmFile(songId, karaokeTakeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1_024) { 7 })
        }
        val karaokeSummary = DiagnosisSummaryDto(
            takeId = karaokeTakeId,
            songId = songId,
            createdAtUtc = "2026-12-27T01:00:00Z",
            mode = SingingMode.KARAOKE,
            baselineSource = BaselineSource.CALIBRATED,
            tier0Status = Tier0Status.WARN,
            tier0Warnings = listOf(Tier0Warning.SYS_HIGH_NOISE, Tier0Warning.SYS_AGC_SUSPECTED),
            octaveShift = 1,
            takeStartMediaFrame = 96_000L,
            soloMetrics = SoloMetricsDto(12_000L, 70.0, 14.0, 24.0),
            karaokeMetrics = KaraokeMetricsDto(91.5, -4.0, 12.0, 8.0, false),
            priorityIssues = listOf(
                FindingDto(
                    ruleId = "KARA_PITCH_FLAT",
                    category = FindingCategory.PRIORITY,
                    tier = 1,
                    priority = 9,
                    isVocalSafetyLoad = false,
                    messageKey = "finding.pitch.flat",
                    params = mapOf("cents" to ParamValue.Num(-18.5), "count" to ParamValue.IntVal(3L)),
                    startMs = 10_000L,
                    endMs = 16_000L,
                    isSongWide = false,
                ),
            ),
            timbreOptions = listOf(
                FindingDto(
                    ruleId = "KARA_TIMBRE_WARM",
                    category = FindingCategory.TIMBRE,
                    tier = 2,
                    priority = 4,
                    isVocalSafetyLoad = false,
                    messageKey = "finding.timbre.warm",
                    params = mapOf("label" to ParamValue.Str("warm")),
                    startMs = 0L,
                    endMs = 120_000L,
                    isSongWide = true,
                ),
            ),
            expressionAdvice = listOf(
                ExpressionAdviceDto(
                    ruleId = "KARA_DYNAMICS_BUILD",
                    category = FindingCategory.EXPRESSION_ADVICE,
                    tier = 3,
                    priority = 2,
                    isVocalSafetyLoad = false,
                    messageKey = "advice.dynamics.build",
                    params = mapOf("db" to ParamValue.Num(3.5)),
                    sourceSpan = SourceSpanDto(30_000L, 42_000L, false),
                ),
            ),
            suppressedNotes = listOf(
                SuppressedNoteDto(
                    ruleId = "KARA_SUPPRESSED",
                    messageKey = "note.suppressed",
                    params = mapOf("warn" to ParamValue.Bool(true)),
                ),
            ),
        )
        repository.saveSummary(karaokeSummary)
        lruManager.upsert(
            LruEntry(
                key = TakeSummaryRepository.lruKeyForTake(SingMode.KARAOKE, songId, karaokeTakeId),
                kind = LruItemKind.USER_PCM,
                songId = songId,
                takeId = karaokeTakeId,
                sizeBytes = karaokePcm.length(),
                lastAccessedUtcMs = 1_000L,
                isPinned = false,
                targetFiles = listOf(karaokePcm),
            ),
        )

        val soloTakeId = "solo_evict_1"
        val soloPcm = layout.soloTakeUserPcmFile(soloTakeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1_024) { 9 })
        }
        val soloSummary = DiagnosisSummaryDto(
            takeId = soloTakeId,
            songId = null,
            createdAtUtc = "2026-12-27T02:00:00Z",
            mode = SingingMode.SOLO,
            baselineSource = BaselineSource.CALIBRATED,
            tier0Status = Tier0Status.WARN,
            tier0Warnings = listOf(Tier0Warning.SYS_HPF_SUSPECTED),
            octaveShift = -1,
            takeStartMediaFrame = 24_000L,
            soloMetrics = SoloMetricsDto(15_000L, 84.0, 12.5, 25.0),
            priorityIssues = listOf(
                FindingDto(
                    ruleId = "SOLO_STABILITY_DIP",
                    category = FindingCategory.PRIORITY,
                    tier = 1,
                    priority = 8,
                    isVocalSafetyLoad = true,
                    messageKey = "finding.solo.dip",
                    params = mapOf("score" to ParamValue.Num(62.25)),
                    startMs = 2_000L,
                    endMs = 6_000L,
                    isSongWide = false,
                ),
            ),
            timbreOptions = listOf(
                FindingDto(
                    ruleId = "SOLO_TIMBRE_BRIGHT",
                    category = FindingCategory.TIMBRE,
                    tier = 2,
                    priority = 3,
                    isVocalSafetyLoad = false,
                    messageKey = "finding.timbre.bright",
                    params = mapOf("ratio" to ParamValue.Num(0.61)),
                    startMs = 0L,
                    endMs = 15_000L,
                    isSongWide = true,
                ),
            ),
            expressionAdvice = listOf(
                ExpressionAdviceDto(
                    ruleId = "SOLO_PHRASING_BREATH",
                    category = FindingCategory.EXPRESSION_ADVICE,
                    tier = 3,
                    priority = 1,
                    isVocalSafetyLoad = false,
                    messageKey = "advice.phrasing.breath",
                    params = mapOf("bars" to ParamValue.IntVal(2L)),
                    sourceSpan = SourceSpanDto(4_000L, 8_000L, false),
                ),
            ),
            suppressedNotes = listOf(
                SuppressedNoteDto(
                    ruleId = "SOLO_SUPPRESSED",
                    messageKey = "note.suppressed",
                    params = mapOf("reason" to ParamValue.Str("hpf")),
                ),
            ),
        )
        repository.saveSummary(soloSummary)
        lruManager.upsert(
            LruEntry(
                key = TakeSummaryRepository.lruKeyForTake(SingMode.SOLO, null, soloTakeId),
                kind = LruItemKind.USER_PCM,
                songId = MiswolfStorageLayout.SOLO_DIR_NAME,
                takeId = soloTakeId,
                sizeBytes = soloPcm.length(),
                lastAccessedUtcMs = 2_000L,
                isPinned = false,
                targetFiles = listOf(soloPcm),
            ),
        )

        val report = lruManager.enforceBudget()
        assertEquals(2, report.evictedKeys.size)
        assertFalse("karaoke user.pcm must be evicted", karaokePcm.exists())
        assertFalse("solo user.pcm must be evicted", soloPcm.exists())
        assertTrue("karaoke take_summary.json must survive", layout.takeSummaryFile(songId, karaokeTakeId).exists())
        assertTrue("solo take_summary.json must survive", layout.soloTakeSummaryFile(soloTakeId).exists())

        val controller = GrowthStateController(repository, lruManager)
        val state = controller.uiState.value

        assertEquals(2, state.historyTakes.size)
        // Newest first: solo (02:00) then karaoke (01:00).
        assertEquals(soloTakeId, state.historyTakes[0].takeId)
        assertFalse(state.historyTakes[0].hasPcmAudio)
        assertEquals(BaselineSource.CALIBRATED, state.historyTakes[0].baselineSource)

        assertEquals(karaokeTakeId, state.historyTakes[1].takeId)
        assertFalse(state.historyTakes[1].hasPcmAudio)
        assertEquals(BaselineSource.CALIBRATED, state.historyTakes[1].baselineSource)
        assertEquals("青い空", state.historyTakes[1].songTitle)
        assertEquals(91.5, state.historyTakes[1].primaryScore, 1e-9)

        // Trend points chronological: karaoke (01:00) then solo (02:00).
        assertEquals(2, state.trendPoints.size)
        assertEquals(karaokeTakeId, state.trendPoints[0].takeId)
        assertEquals(91.5, state.trendPoints[0].score, 1e-9)
        assertEquals(soloTakeId, state.trendPoints[1].takeId)
        assertEquals(84.0, state.trendPoints[1].score, 1e-9)

        // Full summary reload still restores all DTO fields verbatim for both modes.
        val reloadedKaraoke = repository.loadSummary(karaokeTakeId, SingMode.KARAOKE, songId)
        assertNotNull(reloadedKaraoke)
        assertEquals(karaokeSummary, reloadedKaraoke!!.summary)
        assertEquals(BaselineSource.CALIBRATED, reloadedKaraoke.summary.baselineSource)
        assertFalse(reloadedKaraoke.hasPcmAudio)

        val reloadedSolo = repository.loadSummary(soloTakeId, SingMode.SOLO, null)
        assertNotNull(reloadedSolo)
        assertEquals(soloSummary, reloadedSolo!!.summary)
        assertEquals(BaselineSource.CALIBRATED, reloadedSolo.summary.baselineSource)
        assertFalse(reloadedSolo.hasPcmAudio)
    }

    @Test
    fun togglePinProtectsTakeFromEvictionAndHandlesMissingEntryGracefully() = runBlocking {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("pin_protect"))
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(leaseManager = leaseManager, maxBytes = 600L)
        val repository = TakeSummaryRepository(layout, lruManager)

        val pinnedTakeId = "solo_keep"
        val evictedTakeId = "solo_drop"

        val pinnedPcm = layout.soloTakeUserPcmFile(pinnedTakeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(500) { 1 })
        }
        val evictedPcm = layout.soloTakeUserPcmFile(evictedTakeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(500) { 2 })
        }

        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = pinnedTakeId,
                createdAtUtc = "2026-12-27T01:00:00Z",
                mode = SingingMode.SOLO,
                baselineSource = BaselineSource.CALIBRATED,
                tier0Status = Tier0Status.PASS,
                soloMetrics = SoloMetricsDto(10_000L, 79.0, 12.0, 20.0),
            ),
        )
        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = evictedTakeId,
                createdAtUtc = "2026-12-27T02:00:00Z",
                mode = SingingMode.SOLO,
                baselineSource = BaselineSource.AUTO_INFERRED,
                tier0Status = Tier0Status.PASS,
                soloMetrics = SoloMetricsDto(10_000L, 73.0, 10.0, 20.0),
            ),
        )

        lruManager.upsert(
            LruEntry(
                key = TakeSummaryRepository.lruKeyForTake(SingMode.SOLO, null, pinnedTakeId),
                kind = LruItemKind.USER_PCM,
                songId = MiswolfStorageLayout.SOLO_DIR_NAME,
                takeId = pinnedTakeId,
                sizeBytes = 500L,
                lastAccessedUtcMs = 1_000L, // Older, so would be evicted first unless pinned.
                isPinned = false,
                targetFiles = listOf(pinnedPcm),
            ),
        )
        lruManager.upsert(
            LruEntry(
                key = TakeSummaryRepository.lruKeyForTake(SingMode.SOLO, null, evictedTakeId),
                kind = LruItemKind.USER_PCM,
                songId = MiswolfStorageLayout.SOLO_DIR_NAME,
                takeId = evictedTakeId,
                sizeBytes = 500L,
                lastAccessedUtcMs = 2_000L,
                isPinned = false,
                targetFiles = listOf(evictedPcm),
            ),
        )

        val controller = GrowthStateController(repository, lruManager)
        controller.onEvent(GrowthUiEvent.TogglePin(pinnedTakeId))
        assertTrue(controller.uiState.value.historyTakes.first { it.takeId == pinnedTakeId }.isPinned)
        val pinEffect = withTimeout(2_000) { controller.effects.first() }
        assertTrue(pinEffect is UiEffect.ShowSnackbar)

        lruManager.enforceBudget()
        assertTrue("Pinned user.pcm must survive eviction", pinnedPcm.exists())
        assertFalse("Unpinned user.pcm must be evicted", evictedPcm.exists())

        // Toggling pin on the evicted take must emit snackbar without crashing.
        controller.onEvent(GrowthUiEvent.TogglePin(evictedTakeId))
        val missingEffect = withTimeout(2_000) { controller.effects.first() }
        assertEquals(
            UiEffect.ShowSnackbar("音声データ退避済みのためピン留め対象外です"),
            missingEffect,
        )
    }

    @Test
    fun tier0RejectedTakeAppearsInHistoryButIsExcludedFromTrendPoints() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("tier0_filter"))
        val repository = TakeSummaryRepository(layout)

        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = "solo_pass_1",
                createdAtUtc = "2026-12-27T01:00:00Z",
                mode = SingingMode.SOLO,
                baselineSource = BaselineSource.CALIBRATED,
                tier0Status = Tier0Status.PASS,
                soloMetrics = SoloMetricsDto(12_000L, 120.0, 10.0, 20.0), // clamped to 100.0
            ),
        )
        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = "solo_reject_2",
                createdAtUtc = "2026-12-27T02:00:00Z",
                mode = SingingMode.SOLO,
                baselineSource = BaselineSource.FALLBACK,
                tier0Status = Tier0Status.REJECT,
                tier0RejectReason = Tier0RejectReason.SYS_CLIPPING,
                soloMetrics = SoloMetricsDto(1_000L, 45.0, 5.0, 8.0),
            ),
        )
        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = "solo_warn_3",
                createdAtUtc = "2026-12-27T03:00:00Z",
                mode = SingingMode.SOLO,
                baselineSource = BaselineSource.AUTO_INFERRED,
                tier0Status = Tier0Status.WARN,
                tier0Warnings = listOf(Tier0Warning.SYS_CLIP_WARN),
                soloMetrics = SoloMetricsDto(9_000L, -5.0, 9.0, 15.0), // clamped to 0.0
            ),
        )

        val controller = GrowthStateController(repository)
        val state = controller.uiState.value

        assertEquals(listOf("solo_warn_3", "solo_reject_2", "solo_pass_1"), state.historyTakes.map { it.takeId })
        assertEquals(listOf("solo_pass_1", "solo_warn_3"), state.trendPoints.map { it.takeId })
        assertEquals(100.0, state.trendPoints[0].score, 1e-9)
        assertEquals(0.0, state.trendPoints[1].score, 1e-9)
    }

    @Test
    fun corruptOversizedAndSymlinkSummariesAreSafelySkipped() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("defensive_guards"))
        val repository = TakeSummaryRepository(layout)

        // 1. Valid take.
        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = "valid_take",
                createdAtUtc = "2026-12-27T01:00:00Z",
                mode = SingingMode.SOLO,
                baselineSource = BaselineSource.CALIBRATED,
                tier0Status = Tier0Status.PASS,
                soloMetrics = SoloMetricsDto(5_000L, 80.0, 10.0, 20.0),
            ),
        )

        // 2. Corrupt JSON.
        layout.soloTakeSummaryFile("corrupt_take").apply {
            parentFile?.mkdirs()
            writeText("{not-valid-json", Charsets.UTF_8)
        }

        // 3. Oversized JSON (> MAX_SUMMARY_BYTES).
        layout.soloTakeSummaryFile("oversized_take").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(TakeSummaryRepository.MAX_SUMMARY_BYTES + 16) { 'a'.code.toByte() })
        }

        // 4. Symlink summary file.
        val externalFile = tempFolder.newFile("external_summary.json")
        externalFile.writeText(
            layout.soloTakeSummaryFile("valid_take").readText(Charsets.UTF_8),
            Charsets.UTF_8,
        )
        val symlinkDir = layout.soloTakeDir("symlink_take").apply { mkdirs() }
        val symlinkFile = File(symlinkDir, MiswolfStorageLayout.TAKE_SUMMARY_JSON_FILE)
        Files.createSymbolicLink(symlinkFile.toPath(), externalFile.toPath())

        // Direct loads return null safely.
        assertNull(repository.loadSummary("corrupt_take", SingMode.SOLO, null))
        assertNull(repository.loadSummary("oversized_take", SingMode.SOLO, null))
        assertNull(repository.loadSummary("symlink_take", SingMode.SOLO, null))
        assertNull(repository.loadSummary("../escape", SingMode.SOLO, null))

        // Scan returns only valid_take without throwing.
        val all = repository.loadAllTakeRecords()
        assertEquals(listOf("valid_take"), all.map { it.summary.takeId })
    }

    @Test
    fun asyncFifoControllerHandlesRefreshTogglePinAndSelectTake() = runBlocking {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("async_fifo"))
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(leaseManager = leaseManager)
        val repository = TakeSummaryRepository(layout, lruManager)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = GrowthStateController(
                repository = repository,
                lruManager = lruManager,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
            )

            assertTrue(controller.uiState.value.historyTakes.isEmpty())

            val songId = "cccccccccccccccc_60000"
            val takeId = "kara_async_1"
            val pcm = layout.takeUserPcmFile(songId, takeId).apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(256) { 3 })
            }
            repository.saveSummary(
                DiagnosisSummaryDto(
                    takeId = takeId,
                    songId = songId,
                    createdAtUtc = "2026-12-27T04:00:00Z",
                    mode = SingingMode.KARAOKE,
                    baselineSource = BaselineSource.CALIBRATED,
                    tier0Status = Tier0Status.PASS,
                    soloMetrics = SoloMetricsDto(10_000L, 75.0, 11.0, 20.0),
                    karaokeMetrics = KaraokeMetricsDto(86.0, 5.0, 10.0, 7.0, false),
                ),
            )
            lruManager.upsert(
                LruEntry(
                    key = TakeSummaryRepository.lruKeyForTake(SingMode.KARAOKE, songId, takeId),
                    kind = LruItemKind.USER_PCM,
                    songId = songId,
                    takeId = takeId,
                    sizeBytes = pcm.length(),
                    lastAccessedUtcMs = 1_000L,
                    isPinned = false,
                    targetFiles = listOf(pcm),
                ),
            )

            controller.refreshHistory()
            controller.onEvent(GrowthUiEvent.TogglePin(takeId))
            controller.onEvent(GrowthUiEvent.SelectTake(takeId = takeId, mode = SingMode.KARAOKE, songId = songId))

            val effects = withTimeout(3_000) {
                controller.effects.take(2).toList()
            }
            assertEquals(UiEffect.ShowSnackbar("音声データをピン留めしました"), effects[0])
            assertEquals(
                UiEffect.NavigateTo(DiagnosisRoute(takeId = takeId, mode = SingMode.KARAOKE, songId = songId)),
                effects[1],
            )
            assertEquals(1, controller.uiState.value.historyTakes.size)
            assertTrue(controller.uiState.value.historyTakes.first().isPinned)
            controller.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun jsonBoundaryAndTitleSanitizationGuards() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("json_boundaries"))
        val repository = TakeSummaryRepository(layout)

        val validSoloMetrics = """{"voiced_duration_ms":5000,"pitch_stability_score":80.0,"dynamics_range_db":10.0,"snr_db":20.0}"""

        // 1. schema_version != 1 rejected.
        layout.soloTakeSummaryFile("bad_schema").apply {
            parentFile?.mkdirs()
            writeText(
                """{"schema_version":2,"take_id":"bad_schema","created_at_utc":"2026-12-27T01:00:00Z","mode":"solo","baseline_source":"fallback","tier0_status":"pass","solo_metrics":$validSoloMetrics}""",
                Charsets.UTF_8,
            )
        }
        assertNull(repository.loadSummary("bad_schema", SingMode.SOLO, null))

        // 2. Non-string take_id: null and 123 rejected.
        layout.soloTakeSummaryFile("null_take_id").apply {
            parentFile?.mkdirs()
            writeText(
                """{"schema_version":1,"take_id":null,"created_at_utc":"2026-12-27T01:00:00Z","mode":"solo","baseline_source":"fallback","tier0_status":"pass","solo_metrics":$validSoloMetrics}""",
                Charsets.UTF_8,
            )
        }
        layout.soloTakeSummaryFile("num_take_id").apply {
            parentFile?.mkdirs()
            writeText(
                """{"schema_version":1,"take_id":123,"created_at_utc":"2026-12-27T01:00:00Z","mode":"solo","baseline_source":"fallback","tier0_status":"pass","solo_metrics":$validSoloMetrics}""",
                Charsets.UTF_8,
            )
        }
        assertNull(repository.loadSummary("null_take_id", SingMode.SOLO, null))
        assertNull(repository.loadSummary("num_take_id", SingMode.SOLO, null))

        // 3. NaN / Infinity rejected.
        layout.soloTakeSummaryFile("nan_metric").apply {
            parentFile?.mkdirs()
            writeText(
                """{"schema_version":1,"take_id":"nan_metric","created_at_utc":"2026-12-27T01:00:00Z","mode":"solo","baseline_source":"fallback","tier0_status":"pass","solo_metrics":{"voiced_duration_ms":5000,"pitch_stability_score":NaN,"dynamics_range_db":10.0,"snr_db":20.0}}""",
                Charsets.UTF_8,
            )
        }
        layout.soloTakeSummaryFile("inf_metric").apply {
            parentFile?.mkdirs()
            writeText(
                """{"schema_version":1,"take_id":"inf_metric","created_at_utc":"2026-12-27T01:00:00Z","mode":"solo","baseline_source":"fallback","tier0_status":"pass","solo_metrics":{"voiced_duration_ms":5000,"pitch_stability_score":Infinity,"dynamics_range_db":10.0,"snr_db":20.0}}""",
                Charsets.UTF_8,
            )
        }
        assertNull(repository.loadSummary("nan_metric", SingMode.SOLO, null))
        assertNull(repository.loadSummary("inf_metric", SingMode.SOLO, null))

        // 4. Path-vs-JSON take_id mismatch rejected.
        layout.soloTakeSummaryFile("path_take_id").apply {
            parentFile?.mkdirs()
            writeText(
                """{"schema_version":1,"take_id":"other_take_id","created_at_utc":"2026-12-27T01:00:00Z","mode":"solo","baseline_source":"fallback","tier0_status":"pass","solo_metrics":$validSoloMetrics}""",
                Charsets.UTF_8,
            )
        }
        assertNull(repository.loadSummary("path_take_id", SingMode.SOLO, null))

        // 5. BiDi / control characters in meta.json title sanitized and clamped to 120 chars.
        val songId = "dddddddddddddddd_120000"
        val songDir = layout.songDir(songId).apply { mkdirs() }
        val dirtyTitle = "\u202E  Hello\t\n\u0007World\u202C " + "A".repeat(200)
        val escapedTitle = dirtyTitle
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("\u0007", "\\u0007")
            .replace("\u202E", "\\u202E")
            .replace("\u202C", "\\u202C")
        File(songDir, MiswolfStorageLayout.META_JSON_FILE)
            .writeText("""{"schema_version":1,"song_id":"$songId","title":"$escapedTitle"}""", Charsets.UTF_8)

        val takeId = "kara_title_test"
        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = takeId,
                songId = songId,
                createdAtUtc = "2026-12-27T03:00:00Z",
                mode = SingingMode.KARAOKE,
                baselineSource = BaselineSource.CALIBRATED,
                tier0Status = Tier0Status.PASS,
                soloMetrics = SoloMetricsDto(5_000L, 80.0, 10.0, 20.0),
                karaokeMetrics = KaraokeMetricsDto(85.0, 0.0, 5.0, 4.0, false),
            ),
        )

        val loaded = repository.loadSummary(takeId, SingMode.KARAOKE, songId)
        assertNotNull(loaded)
        val sanitizedTitle = loaded!!.songTitle
        assertNotNull(sanitizedTitle)
        assertTrue("Expected title length <= 120, got ${sanitizedTitle!!.length}", sanitizedTitle.length <= TakeSummaryRepository.MAX_TITLE_LENGTH)
        assertTrue("Expected sanitized prefix", sanitizedTitle.startsWith("Hello World "))
        assertFalse("BiDi override must be stripped", sanitizedTitle.contains('\u202E'))
        assertFalse("BiDi pop must be stripped", sanitizedTitle.contains('\u202C'))
        assertFalse("Control char must be stripped", sanitizedTitle.contains('\u0007'))
        assertFalse("Tab/newline must be normalized", sanitizedTitle.contains('\t') || sanitizedTitle.contains('\n'))

        // Scan includes only the valid karaoke take.
        assertEquals(listOf(takeId), repository.loadAllTakeRecords().map { it.summary.takeId })
    }

    @Test
    fun concurrentTogglePinEnforceBudgetAndRefreshHasNoExceptionsOrPinnedEviction() {
        val layout = MiswolfStorageLayout(tempFolder.newFolder("concurrent_stress"))
        val leaseManager = ActiveTakeLeaseManager(layout)
        val lruManager = StorageLruManager(leaseManager = leaseManager, maxBytes = 1_024L)
        val repository = TakeSummaryRepository(layout, lruManager)

        val pinnedTakeId = "solo_always_pinned"
        val pinnedPcm = layout.soloTakeUserPcmFile(pinnedTakeId).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(512) { 1 })
        }
        repository.saveSummary(
            DiagnosisSummaryDto(
                takeId = pinnedTakeId,
                createdAtUtc = "2026-12-27T01:00:00Z",
                mode = SingingMode.SOLO,
                baselineSource = BaselineSource.CALIBRATED,
                tier0Status = Tier0Status.PASS,
                soloMetrics = SoloMetricsDto(10_000L, 82.0, 11.0, 22.0),
            ),
        )
        lruManager.upsert(
            LruEntry(
                key = TakeSummaryRepository.lruKeyForTake(SingMode.SOLO, null, pinnedTakeId),
                kind = LruItemKind.USER_PCM,
                songId = MiswolfStorageLayout.SOLO_DIR_NAME,
                takeId = pinnedTakeId,
                sizeBytes = 512L,
                lastAccessedUtcMs = 1L,
                isPinned = true,
                targetFiles = listOf(pinnedPcm),
            ),
        )

        val churnTakeIds = (1..20).map { "solo_churn_$it" }
        for ((idx, id) in churnTakeIds.withIndex()) {
            val pcm = layout.soloTakeUserPcmFile(id).apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(256) { (idx + 2).toByte() })
            }
            repository.saveSummary(
                DiagnosisSummaryDto(
                    takeId = id,
                    createdAtUtc = "2026-12-27T02:%02d:00Z".format(idx),
                    mode = SingingMode.SOLO,
                    baselineSource = BaselineSource.AUTO_INFERRED,
                    tier0Status = Tier0Status.PASS,
                    soloMetrics = SoloMetricsDto(8_000L, 70.0 + idx, 10.0, 20.0),
                ),
            )
            lruManager.upsert(
                LruEntry(
                    key = TakeSummaryRepository.lruKeyForTake(SingMode.SOLO, null, id),
                    kind = LruItemKind.USER_PCM,
                    songId = MiswolfStorageLayout.SOLO_DIR_NAME,
                    takeId = id,
                    sizeBytes = 256L,
                    lastAccessedUtcMs = 100L + idx,
                    isPinned = false,
                    targetFiles = listOf(pcm),
                ),
            )
        }

        val controller = GrowthStateController(repository, lruManager)
        val failure = AtomicReference<Throwable?>(null)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(4)
        val executor = Executors.newFixedThreadPool(4)
        try {
            executor.submit {
                try {
                    startLatch.await()
                    repeat(50) { i ->
                        controller.onEvent(GrowthUiEvent.TogglePin(churnTakeIds[i % churnTakeIds.size]))
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }
            executor.submit {
                try {
                    startLatch.await()
                    repeat(30) {
                        lruManager.enforceBudget()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }
            executor.submit {
                try {
                    startLatch.await()
                    repeat(40) {
                        controller.refreshHistory()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }
            executor.submit {
                try {
                    startLatch.await()
                    repeat(50) { i ->
                        val targetId = churnTakeIds[(i * 7) % churnTakeIds.size]
                        lruManager.togglePinnedByTakeId(targetId)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }

            startLatch.countDown()
            assertTrue("Stress test timed out", doneLatch.await(15, TimeUnit.SECONDS))
            assertNull("Unexpected exception during concurrent stress: ${failure.get()}", failure.get())
            assertTrue("Pinned user.pcm must never be evicted", pinnedPcm.exists())
            assertTrue(
                "Pinned take must remain marked pinned in LRU index",
                lruManager.snapshot().any { it.takeId == pinnedTakeId && it.isPinned },
            )
            // All summaries must survive intact.
            assertEquals(1 + churnTakeIds.size, repository.loadAllTakeRecords().size)
        } finally {
            controller.close()
            executor.shutdownNow()
        }
    }
}
