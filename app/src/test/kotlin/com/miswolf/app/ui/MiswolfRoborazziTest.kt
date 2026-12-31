package com.miswolf.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.components.SeparationMiniBar
import com.miswolf.app.ui.components.StartupPitchStaircaseContent
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.screens.CalibrationModal
import com.miswolf.app.ui.screens.DiagnosisScreen
import com.miswolf.app.ui.screens.GrowthScreen
import com.miswolf.app.ui.screens.HomeScreen
import com.miswolf.app.ui.screens.KaraokeScreen
import com.miswolf.app.ui.screens.SettingsSheet
import com.miswolf.app.ui.screens.SingScreen
import com.miswolf.app.ui.state.CalibrationPhase
import com.miswolf.app.ui.state.CalibrationPhaseStatus
import com.miswolf.app.ui.state.CalibrationUiState
import com.miswolf.app.ui.state.DiagnosisTab
import com.miswolf.app.ui.state.DiagnosisUiState
import com.miswolf.app.ui.state.GrowthTrendPoint
import com.miswolf.app.ui.state.GrowthUiState
import com.miswolf.app.ui.state.HistoryTakeItem
import com.miswolf.app.ui.state.HomeUiState
import com.miswolf.app.ui.state.KaraokeUiState
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.SettingsUiState
import com.miswolf.app.ui.state.SingUiState
import com.miswolf.app.ui.state.SongListItem
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.theme.MiswolfTheme
import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.FindingDto
import com.miswolf.domain.contracts.KaraokeMetricsDto
import com.miswolf.domain.contracts.ParamValue
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.SoloMetricsDto
import com.miswolf.domain.contracts.Tier0Status
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * CI Roborazzi visual regression suite per DD-6 §7 (`roborazzi-visual-regression` job).
 *
 * Captures all 5 screens plus modal/sheet/mini-bar states at `360dp`:
 * - `HomeScreen` (`1.0x`, `1.3x`)
 * - `KaraokeScreen` (`1.0x`, `1.3x`)
 * - `GrowthScreen` (`1.0x`, `1.3x` with PCM-evicted take and pinned take)
 * - `SingScreen` (`1.0x`, `1.3x`)
 * - `DiagnosisScreen` (`1.3x` base + `CorrectionDetailSheet` vocal safety and 2-choice timbre variants)
 * - `CalibrationModal` (`1.0x`, `1.3x`)
 * - `SettingsSheet` (`1.0x`, `1.3x`, with 4GB RAM disabled `htdemucs` note)
 * - `SeparationMiniBar` (`1.0x`, `1.3x`, active progress + thermal paused variant)
 *
 * Executed in Linux CI (`ubuntu-latest`) with pinned `fonts-noto-cjk` to avoid
 * host font-metric drift.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class MiswolfRoborazziTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun captureAtFontScale(
        filePath: String,
        fontScale: Float,
        useDialogNode: Boolean = false,
        disableAutoAdvance: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        if (disableAutoAdvance) {
            composeTestRule.mainClock.autoAdvance = false
        }
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
            ) {
                MiswolfTheme {
                    content()
                }
            }
        }
        if (disableAutoAdvance) {
            repeat(2) {
                composeTestRule.mainClock.advanceTimeByFrame()
            }
        }
        if (useDialogNode) {
            if (!disableAutoAdvance) {
                composeTestRule.waitForIdle()
            }
            composeTestRule.onNode(isDialog()).captureRoboImage(filePath)
        } else {
            composeTestRule.onRoot().captureRoboImage(filePath)
        }
    }

    private fun sampleHomeState(): HomeUiState = HomeUiState(
        quickSingSongs = listOf(
            SongListItem(songId = "song-1", title = "Sample Track A", durationMs = 215_000L),
            SongListItem(songId = "song-2", title = "Sample Track B", durationMs = 198_000L),
        ),
        needsCalibration = false,
    )

    private fun sampleKaraokeState(): KaraokeUiState = KaraokeUiState(
        songs = listOf(
            SongListItem(songId = "song-1", title = "Sample Track A", durationMs = 215_000L),
            SongListItem(songId = "song-2", title = "Sample Track B (長めの曲名テスト)", durationMs = 284_000L),
        ),
        importError = null,
    )

    private fun sampleGrowthState(): GrowthUiState = GrowthUiState(
        trendPoints = listOf(
            GrowthTrendPoint("take-1", "2026-12-20T10:00:00Z", 71.0, SingMode.KARAOKE),
            GrowthTrendPoint("take-2", "2026-12-22T12:30:00Z", 76.5, SingMode.SOLO),
            GrowthTrendPoint("take-3", "2026-12-25T18:15:00Z", 82.0, SingMode.KARAOKE),
        ),
        historyTakes = listOf(
            HistoryTakeItem(
                takeId = "take-3",
                mode = SingMode.KARAOKE,
                songId = "song-1",
                songTitle = "Sample Track A",
                createdAtUtc = "2026-12-25T18:15:00Z",
                primaryScore = 82.0,
                hasPcmAudio = true,
                isPinned = true,
                baselineSource = BaselineSource.CALIBRATED,
            ),
            HistoryTakeItem(
                takeId = "take-1",
                mode = SingMode.KARAOKE,
                songId = "song-2",
                songTitle = "Sample Track B",
                createdAtUtc = "2026-12-20T10:00:00Z",
                primaryScore = 71.0,
                hasPcmAudio = false,
                isPinned = false,
                baselineSource = BaselineSource.AUTO_INFERRED,
            ),
        ),
    )

    private fun sampleSettingsState(): SettingsUiState = SettingsUiState(
        selectedModelId = "umxhq",
        isHtDemucsAvailable = false,
        cacheLimitMib = 512,
        usedCacheBytes = 248L * 1024L * 1024L,
        tempFilesBytes = 32L * 1024L * 1024L,
        separatedAudioBytes = 216L * 1024L * 1024L,
    )

    private fun sampleSingState(): SingUiState = SingUiState(
        mode = SingMode.KARAOKE,
        songTitle = "Sample Track A",
        isRecording = true,
        currentPageIndex = 0,
        totalPages = 4,
        currentLyricLine = "サンプル歌詞ライン",
    )

    private fun sampleVocalSafetyFinding(): FindingDto = FindingDto(
        ruleId = "VOC_STRAIN_HIGH",
        category = FindingCategory.PRIORITY,
        tier = 1,
        priority = 1,
        isVocalSafetyLoad = true,
        messageKey = "issue.voc_strain_high",
        params = mapOf(
            "note_name" to ParamValue.Str("A4"),
            "stability_drop_pct" to ParamValue.Num(23.5),
        ),
        startMs = 45_000L,
        endMs = 52_000L,
        isSongWide = false,
    )

    private fun sampleTimbreOptionFinding(): FindingDto = FindingDto(
        ruleId = "OPT_HUSKY_TIMBRE",
        category = FindingCategory.TIMBRE,
        tier = 2,
        priority = 10,
        isVocalSafetyLoad = false,
        messageKey = "opt.husky_timbre",
        params = mapOf(
            "note_name" to ParamValue.Str("E4"),
        ),
        startMs = 30_000L,
        endMs = 38_000L,
        isSongWide = false,
    )

    private fun sampleDiagnosisReadyState(): DiagnosisUiState.Ready {
        val safetyFinding = sampleVocalSafetyFinding()
        return DiagnosisUiState.Ready(
            summary = DiagnosisSummaryDto(
                takeId = "take-001",
                songId = "song-1",
                createdAtUtc = "2026-12-26T00:00:00Z",
                mode = SingingMode.KARAOKE,
                baselineSource = BaselineSource.CALIBRATED,
                tier0Status = Tier0Status.PASS,
                soloMetrics = SoloMetricsDto(
                    voicedDurationMs = 42_000L,
                    pitchStabilityScore = 76.0,
                    dynamicsRangeDb = 14.5,
                    snrDb = 24.0,
                ),
                karaokeMetrics = KaraokeMetricsDto(
                    pitchMatchPct = 78.5,
                    rhythmErrorMeanMs = -12.0,
                    rhythmAbsErrorMeanMs = 28.0,
                    rhythmErrorSdMs = 31.5,
                    rhythmLagSaturated = false,
                ),
                priorityIssues = listOf(safetyFinding),
            ),
            selectedTab = DiagnosisTab.COMPARE,
            activeDetailFinding = safetyFinding,
            hasUserPcm = true,
            hasSongAudio = true,
        )
    }

    private fun sampleCalibrationState(): CalibrationUiState = CalibrationUiState(
        currentPhase = CalibrationPhase.LATENCY_LOOPBACK,
        phaseStatus = CalibrationPhaseStatus.Succeeded,
        noiseFloorDbfs = -52.0f,
        floorClampRatio = 0.02f,
        latencyOffsetSamples = 2_400L,
    )

    @Test
    fun homeScreen_360dp_fontScale1_0() {
        val state = sampleHomeState()
        captureAtFontScale("roborazzi/home_360dp_1.0x.png", fontScale = 1.0f) {
            HomeScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun homeScreen_360dp_fontScale1_3() {
        val state = sampleHomeState()
        captureAtFontScale("roborazzi/home_360dp_1.3x.png", fontScale = 1.3f) {
            HomeScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun startupPitchStaircase_360dp_fontScale1_0() {
        captureAtFontScale("roborazzi/startup_pitch_staircase_360dp_1.0x.png", fontScale = 1.0f) {
            StartupPitchStaircaseContent(progressProvider = { 0.42f })
        }
    }

    @Test
    fun startupPitchStaircase_360dp_fontScale1_3() {
        captureAtFontScale("roborazzi/startup_pitch_staircase_360dp_1.3x.png", fontScale = 1.3f) {
            StartupPitchStaircaseContent(progressProvider = { 0.42f })
        }
    }

    @Test
    fun karaokeScreen_360dp_fontScale1_0() {
        val state = sampleKaraokeState()
        captureAtFontScale("roborazzi/karaoke_360dp_1.0x.png", fontScale = 1.0f) {
            KaraokeScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun karaokeScreen_360dp_fontScale1_3() {
        val state = sampleKaraokeState()
        captureAtFontScale("roborazzi/karaoke_360dp_1.3x.png", fontScale = 1.3f) {
            KaraokeScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun growthScreen_360dp_fontScale1_0() {
        val state = sampleGrowthState()
        captureAtFontScale("roborazzi/growth_360dp_1.0x.png", fontScale = 1.0f) {
            GrowthScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun growthScreen_360dp_fontScale1_3() {
        val state = sampleGrowthState()
        captureAtFontScale("roborazzi/growth_360dp_1.3x.png", fontScale = 1.3f) {
            GrowthScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun singScreen_360dp() {
        val state = sampleSingState()
        val frameState = SingCanvasFrameState()
        captureAtFontScale(
            filePath = "roborazzi/sing_360dp_1.0x.png",
            fontScale = 1.0f,
            disableAutoAdvance = true,
        ) {
            SingScreen(state = state, frameState = frameState, onEvent = {})
        }
    }

    @Test
    fun singScreen_360dp_fontScale1_3() {
        val state = sampleSingState()
        val frameState = SingCanvasFrameState()
        captureAtFontScale(
            filePath = "roborazzi/sing_360dp_1.3x.png",
            fontScale = 1.3f,
            disableAutoAdvance = true,
        ) {
            SingScreen(state = state, frameState = frameState, onEvent = {})
        }
    }

    @Test
    fun diagnosisScreen_withVocalSafetyCorrectionDetailSheet() {
        val state = sampleDiagnosisReadyState()
        captureAtFontScale(
            filePath = "roborazzi/diagnosis_vocal_safety_sheet_360dp.png",
            fontScale = 1.0f,
            useDialogNode = true,
        ) {
            DiagnosisScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun diagnosisScreen_withTimbreTwoChoiceCorrectionDetailSheet() {
        val state = sampleDiagnosisReadyState().copy(
            activeDetailFinding = sampleTimbreOptionFinding(),
        )
        captureAtFontScale(
            filePath = "roborazzi/diagnosis_timbre_option_sheet_360dp.png",
            fontScale = 1.0f,
            useDialogNode = true,
        ) {
            DiagnosisScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun diagnosisScreen_360dp_fontScale1_3() {
        val state = sampleDiagnosisReadyState().copy(activeDetailFinding = null)
        captureAtFontScale("roborazzi/diagnosis_360dp_1.3x.png", fontScale = 1.3f) {
            DiagnosisScreen(state = state, onEvent = {})
        }
    }

    @Test
    fun calibrationModal_360dp() {
        val state = sampleCalibrationState()
        captureAtFontScale("roborazzi/calibration_modal_360dp.png", fontScale = 1.0f) {
            CalibrationModal(state = state, onEvent = {}, onDismiss = {})
        }
    }

    @Test
    fun calibrationModal_360dp_fontScale1_3() {
        val state = sampleCalibrationState()
        captureAtFontScale("roborazzi/calibration_modal_360dp_1.3x.png", fontScale = 1.3f) {
            CalibrationModal(state = state, onEvent = {}, onDismiss = {})
        }
    }

    @Test
    fun settingsSheet_360dp_fontScale1_0() {
        val state = sampleSettingsState()
        captureAtFontScale(
            filePath = "roborazzi/settings_sheet_360dp_1.0x.png",
            fontScale = 1.0f,
            useDialogNode = true,
        ) {
            SettingsSheet(state = state, onEvent = {}, onDismiss = {})
        }
    }

    @Test
    fun settingsSheet_360dp_fontScale1_3() {
        val state = sampleSettingsState()
        captureAtFontScale(
            filePath = "roborazzi/settings_sheet_360dp_1.3x.png",
            fontScale = 1.3f,
            useDialogNode = true,
        ) {
            SettingsSheet(state = state, onEvent = {}, onDismiss = {})
        }
    }

    @Test
    fun separationMiniBar_360dp_active() {
        val banner = SeparationBannerState(
            jobId = 1L,
            title = "Sample Track A",
            progressPct = 42,
            isPaused = false,
            isThermalWaiting = false,
            thermalLevel = ThermalLevel.NORMAL,
        )
        captureAtFontScale("roborazzi/separation_minibar_active_360dp.png", fontScale = 1.0f) {
            SeparationMiniBar(banner = banner, onAction = {})
        }
    }

    @Test
    fun separationMiniBar_360dp_active_fontScale1_3() {
        val banner = SeparationBannerState(
            jobId = 1L,
            title = "Sample Track A",
            progressPct = 42,
            isPaused = false,
            isThermalWaiting = false,
            thermalLevel = ThermalLevel.NORMAL,
        )
        captureAtFontScale("roborazzi/separation_minibar_active_360dp_1.3x.png", fontScale = 1.3f) {
            SeparationMiniBar(banner = banner, onAction = {})
        }
    }

    @Test
    fun separationMiniBar_360dp_thermalPaused() {
        val banner = SeparationBannerState(
            jobId = 1L,
            title = "Sample Track A",
            progressPct = 67,
            isPaused = true,
            isThermalWaiting = true,
            thermalLevel = ThermalLevel.SEVERE,
        )
        captureAtFontScale("roborazzi/separation_minibar_thermal_paused_360dp.png", fontScale = 1.0f) {
            SeparationMiniBar(banner = banner, onAction = {})
        }
    }

    @Test
    fun separationMiniBar_360dp_thermalPaused_fontScale1_3() {
        val banner = SeparationBannerState(
            jobId = 1L,
            title = "Sample Track A",
            progressPct = 67,
            isPaused = true,
            isThermalWaiting = true,
            thermalLevel = ThermalLevel.SEVERE,
        )
        captureAtFontScale("roborazzi/separation_minibar_thermal_paused_360dp_1.3x.png", fontScale = 1.3f) {
            SeparationMiniBar(banner = banner, onAction = {})
        }
    }
}
