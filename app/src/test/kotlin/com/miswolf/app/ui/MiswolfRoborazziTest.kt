package com.miswolf.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.screens.CalibrationModal
import com.miswolf.app.ui.screens.DiagnosisScreen
import com.miswolf.app.ui.screens.HomeScreen
import com.miswolf.app.ui.screens.SingScreen
import com.miswolf.app.ui.state.CalibrationPhase
import com.miswolf.app.ui.state.CalibrationPhaseStatus
import com.miswolf.app.ui.state.CalibrationUiState
import com.miswolf.app.ui.state.DiagnosisTab
import com.miswolf.app.ui.state.DiagnosisUiState
import com.miswolf.app.ui.state.HomeUiState
import com.miswolf.app.ui.state.SingUiState
import com.miswolf.app.ui.state.SongListItem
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
 * Captures:
 * - `HomeScreen` at `360dp`, `fontScale = 1.0f` and `1.3f`
 * - `SingScreen`
 * - `DiagnosisScreen` (including `CorrectionDetailSheet` with vocal safety alert) at `1.0f` and `1.3f`
 * - `CalibrationModal`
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

    private fun sampleHomeState(): HomeUiState = HomeUiState(
        quickSingSongs = listOf(
            SongListItem(songId = "song-1", title = "Sample Track A", durationMs = 215_000L),
            SongListItem(songId = "song-2", title = "Sample Track B", durationMs = 198_000L),
        ),
        needsCalibration = false,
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
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 1.0f),
            ) {
                MiswolfTheme {
                    HomeScreen(state = state, onEvent = {})
                }
            }
        }
        composeTestRule.onRoot().captureRoboImage("roborazzi/home_360dp_1.0x.png")
    }

    @Test
    fun homeScreen_360dp_fontScale1_3() {
        val state = sampleHomeState()
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 1.3f),
            ) {
                MiswolfTheme {
                    HomeScreen(state = state, onEvent = {})
                }
            }
        }
        composeTestRule.onRoot().captureRoboImage("roborazzi/home_360dp_1.3x.png")
    }

    @Test
    fun singScreen_360dp() {
        val state = sampleSingState()
        val frameState = SingCanvasFrameState()
        composeTestRule.setContent {
            MiswolfTheme {
                SingScreen(state = state, frameState = frameState, onEvent = {})
            }
        }
        composeTestRule.onRoot().captureRoboImage("roborazzi/sing_360dp_1.0x.png")
    }

    @Test
    fun diagnosisScreen_withVocalSafetyCorrectionDetailSheet() {
        val state = sampleDiagnosisReadyState()
        composeTestRule.setContent {
            MiswolfTheme {
                DiagnosisScreen(state = state, onEvent = {})
            }
        }
        composeTestRule.onRoot().captureRoboImage("roborazzi/diagnosis_vocal_safety_sheet_360dp.png")
    }

    @Test
    fun diagnosisScreen_360dp_fontScale1_3() {
        val state = sampleDiagnosisReadyState()
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 1.3f),
            ) {
                MiswolfTheme {
                    DiagnosisScreen(state = state, onEvent = {})
                }
            }
        }
        composeTestRule.onRoot().captureRoboImage("roborazzi/diagnosis_360dp_1.3x.png")
    }

    @Test
    fun calibrationModal_360dp() {
        val state = sampleCalibrationState()
        composeTestRule.setContent {
            MiswolfTheme {
                CalibrationModal(state = state, onEvent = {})
            }
        }
        composeTestRule.onRoot().captureRoboImage("roborazzi/calibration_modal_360dp.png")
    }
}
