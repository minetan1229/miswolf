package com.miswolf.app.ui.state

import com.miswolf.app.storage.ActiveTakeLeaseManager
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.domain.contracts.BaselineSource
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.FindingDto
import com.miswolf.domain.contracts.Tier0RejectReason
import com.miswolf.domain.contracts.Tier0Warning
import com.miswolf.domain.contracts.VoiceBaselineDto
import java.util.concurrent.atomic.AtomicBoolean

enum class DiagnosisTab {
    COMPARE,
    SCORE,
}

/**
 * Mix presets matching DD-6 §3 / DD-1 `nativeSetCompareMix`.
 */
enum class CompareMixPreset(
    val refWeight: Float,
    val userWeight: Float,
    val instWeight: Float,
) {
    REF_ONLY(refWeight = 1.0f, userWeight = 0.0f, instWeight = 0.7f),
    BALANCED(refWeight = 0.7f, userWeight = 0.7f, instWeight = 0.7f),
    USER_ONLY(refWeight = 0.0f, userWeight = 1.0f, instWeight = 0.7f),
}

enum class ThermalLevel {
    NORMAL,
    LIGHT,
    MODERATE,
    SEVERE,
}

enum class SeparationMiniBarAction {
    PAUSE,
    RESUME,
    CANCEL,
}

data class SeparationBannerState(
    val jobId: Long,
    val title: String,
    val progressPct: Int,
    val isPaused: Boolean = false,
    val isThermalWaiting: Boolean = false,
    val thermalLevel: ThermalLevel = ThermalLevel.NORMAL,
)

data class SongListItem(
    val songId: String,
    val title: String,
    val durationMs: Long,
    val hasCoverArt: Boolean = false,
    val hasRefFeatures: Boolean = true,
)

data class GrowthTrendPoint(
    val takeId: String,
    val createdAtUtc: String,
    val score: Double,
    val mode: SingMode,
)

data class HistoryTakeItem(
    val takeId: String,
    val mode: SingMode,
    val songId: String? = null,
    val songTitle: String? = null,
    val createdAtUtc: String,
    val primaryScore: Double,
    val hasPcmAudio: Boolean,
    val isPinned: Boolean = false,
    val baselineSource: BaselineSource = BaselineSource.FALLBACK,
)

// -----------------------------------------------------------------------------
// Home
// -----------------------------------------------------------------------------

data class HomeUiState(
    val lastTakeSummary: DiagnosisSummaryDto? = null,
    val quickSingSongs: List<SongListItem> = emptyList(),
    val needsCalibration: Boolean = false,
    val separationBanner: SeparationBannerState? = null,
)

sealed interface HomeUiEvent {
    data object ClickQuickStartSolo : HomeUiEvent
    data object ClickOpenKaraokeTab : HomeUiEvent
    data class ClickSong(val songId: String) : HomeUiEvent
    data class ClickLastTake(
        val takeId: String,
        val mode: SingMode,
        val songId: String? = null,
    ) : HomeUiEvent
    data object ClickOpenSettings : HomeUiEvent
    data object ClickOpenCalibration : HomeUiEvent
    data class MiniBarAction(val action: SeparationMiniBarAction) : HomeUiEvent
}

// -----------------------------------------------------------------------------
// Karaoke
// -----------------------------------------------------------------------------

data class InstalledModelSummary(
    val modelId: String,
    val sourceType: Int,
)

data class KaraokeUiState(
    val songs: List<SongListItem> = emptyList(),
    val installedModels: List<InstalledModelSummary> = emptyList(),
    val isImportingModel: Boolean = false,
    val importError: String? = null,
    val separationBanner: SeparationBannerState? = null,
) {
    val hasAvailableModel: Boolean
        get() = installedModels.isNotEmpty()
}

sealed interface KaraokeUiEvent {
    data object ClickAddSong : KaraokeUiEvent
    data object ClickImportModel : KaraokeUiEvent
    data class OnModelManifestSelected(val uri: String) : KaraokeUiEvent
    data class OnModelOnnxSelected(val uri: String) : KaraokeUiEvent
    data class OnSafUriSelected(val uri: String) : KaraokeUiEvent
    data object DismissImportError : KaraokeUiEvent
    data class ClickSong(val songId: String) : KaraokeUiEvent
    data class MiniBarAction(val action: SeparationMiniBarAction) : KaraokeUiEvent
}

// -----------------------------------------------------------------------------
// Growth
// -----------------------------------------------------------------------------

data class GrowthUiState(
    val trendPoints: List<GrowthTrendPoint> = emptyList(),
    val historyTakes: List<HistoryTakeItem> = emptyList(),
)

sealed interface GrowthUiEvent {
    data class SelectTake(
        val takeId: String,
        val mode: SingMode,
        val songId: String? = null,
    ) : GrowthUiEvent
    data class TogglePin(val takeId: String) : GrowthUiEvent
    data object RefreshHistory : GrowthUiEvent
}

// -----------------------------------------------------------------------------
// Sing (low-frequency state ONLY — zero high-frequency frame fields!)
// -----------------------------------------------------------------------------

data class SingUiState(
    val mode: SingMode = SingMode.SOLO,
    val songTitle: String? = null,
    val isRecording: Boolean = false,
    val isBusyPausingSeparation: Boolean = false,
    val showNuanceMarkers: Boolean = true,
    val octaveShift: Int = 0,
    val octaveShiftLabel: String = "0",
    val currentPageIndex: Int = 0,
    val totalPages: Int = 0,
    val currentLyricLine: String? = null,
    val abLoopRangeMs: Pair<Long, Long>? = null,
    val btMicWarning: Boolean = false,
    val thermalWarning: ThermalLevel = ThermalLevel.NORMAL,
    val audioError: Int? = null,
    val focusBannerRuleId: String? = null,
)

sealed interface SingUiEvent {
    data object ToggleRecording : SingUiEvent
    data object ClickStepBack : SingUiEvent
    data object ToggleAbLoop : SingUiEvent
    data object ClearAbLoop : SingUiEvent
    data object ToggleNuanceMarkers : SingUiEvent
    data object CycleOctaveShift : SingUiEvent
    data class SelectPage(val index: Int) : SingUiEvent
    data object ClickBack : SingUiEvent
    data object ConfirmDiscardOnBack : SingUiEvent
    data object DismissBtMicWarning : SingUiEvent
    data object DismissAudioError : SingUiEvent
}

// -----------------------------------------------------------------------------
// Diagnosis
// -----------------------------------------------------------------------------

sealed interface DiagnosisUiState {
    data class LoadingSkeleton(
        val takeId: String,
        val mode: SingMode,
    ) : DiagnosisUiState

    data class RegeneratingRefFeatures(
        val songId: String,
        val progressPct: Int,
    ) : DiagnosisUiState

    data class Tier0Rejected(
        val rejectReason: Tier0RejectReason,
        val actionHint: String,
    ) : DiagnosisUiState

    data class Error(
        val statusCode: Int,
        val actionHint: String,
        val canRetry: Boolean,
    ) : DiagnosisUiState

    data class Ready(
        val summary: DiagnosisSummaryDto,
        val tier0Warnings: List<Tier0Warning> = emptyList(),
        val selectedTab: DiagnosisTab = DiagnosisTab.COMPARE,
        val mixPreset: CompareMixPreset = CompareMixPreset.BALANCED,
        val lrSplit: Boolean = false,
        val isPlaying: Boolean = false,
        val expandedSections: Set<FindingCategory> = emptySet(),
        val activeDetailFinding: FindingDto? = null,
        val hasUserPcm: Boolean = true,
        val hasSongAudio: Boolean = false,
    ) : DiagnosisUiState
}

sealed interface DiagnosisUiEvent {
    data class SelectTab(val tab: DiagnosisTab) : DiagnosisUiEvent
    data class SelectMixPreset(val preset: CompareMixPreset) : DiagnosisUiEvent
    data object ToggleLrSplit : DiagnosisUiEvent
    data object TogglePlayPause : DiagnosisUiEvent
    data class SeekTo(val ms: Long) : DiagnosisUiEvent
    data class ToggleSection(val category: FindingCategory) : DiagnosisUiEvent
    data class OpenFindingDetail(val finding: FindingDto) : DiagnosisUiEvent
    data object DismissFindingDetail : DiagnosisUiEvent
    data class SelectTimbreChoice(val ruleId: String, val keepAsTrait: Boolean) : DiagnosisUiEvent
    data object ToggleAbLoopPlayback : DiagnosisUiEvent
    data class RetryWithFocus(val finding: FindingDto?) : DiagnosisUiEvent
    data object ClickRerecord : DiagnosisUiEvent
    data object ClickOpenCalibration : DiagnosisUiEvent
    data object CancelRegeneration : DiagnosisUiEvent
    data object ClickBack : DiagnosisUiEvent
}

// -----------------------------------------------------------------------------
// Calibration
// -----------------------------------------------------------------------------

enum class CalibrationPhase {
    SILENCE_NOISE_FLOOR,
    LATENCY_LOOPBACK,
    CHEST_BASELINE,
    FALSETTO_BASELINE,
}

sealed interface CalibrationPhaseStatus {
    data object Idle : CalibrationPhaseStatus
    data object Running : CalibrationPhaseStatus
    data object Succeeded : CalibrationPhaseStatus
    data object LowSnrFallback : CalibrationPhaseStatus
    data object Skipped : CalibrationPhaseStatus
    data class Error(val code: Int) : CalibrationPhaseStatus
}

data class CalibrationUiState(
    val currentPhase: CalibrationPhase = CalibrationPhase.SILENCE_NOISE_FLOOR,
    val phaseStatus: CalibrationPhaseStatus = CalibrationPhaseStatus.Idle,
    val noiseFloorDbfs: Float = -60.0f,
    val floorClampRatio: Float = 0.0f,
    val latencyOffsetSamples: Long = 0L,
    val chestBaseline: VoiceBaselineDto? = null,
    val falsettoBaseline: VoiceBaselineDto? = null,
    val isRouteInvalidated: Boolean = false,
)

sealed interface CalibrationUiEvent {
    data class SelectPhase(val phase: CalibrationPhase) : CalibrationUiEvent
    data object NextPhase : CalibrationUiEvent
    data class StartPhase(val phase: CalibrationPhase) : CalibrationUiEvent
    data object SkipOptionalPhase : CalibrationUiEvent
    data class UpdateManualLatency(val offsetSamples: Long) : CalibrationUiEvent
    data object ApplyAndClose : CalibrationUiEvent
    data object Dismiss : CalibrationUiEvent
}

// -----------------------------------------------------------------------------
// Settings
// -----------------------------------------------------------------------------

enum class DeleteTarget {
    TEMP_FILES,
    SEPARATED_AUDIO,
}

data class SettingsUiState(
    val selectedModelId: String = "umxhq",
    val isHtDemucsAvailable: Boolean = false,
    val cacheLimitMib: Int = 512,
    val usedCacheBytes: Long = 0L,
    val tempFilesBytes: Long = 0L,
    val separatedAudioBytes: Long = 0L,
    val pendingDeleteTarget: DeleteTarget? = null,
    val isDeleting: Boolean = false,
)

sealed interface SettingsUiEvent {
    data class SelectModel(val modelId: String) : SettingsUiEvent
    data class SelectCacheLimit(val cacheLimitMib: Int) : SettingsUiEvent
    data class RequestDelete(val target: DeleteTarget) : SettingsUiEvent
    data object ConfirmDelete : SettingsUiEvent
    data object DismissDelete : SettingsUiEvent
}

// -----------------------------------------------------------------------------
// One-shot UI Effects
// -----------------------------------------------------------------------------

sealed interface UiEffect {
    data class NavigateTo(val route: Any) : UiEffect
    data object NavigateBack : UiEffect
    data class ShowSnackbar(val message: String) : UiEffect
    data object LaunchSafAudioPicker : UiEffect
    data object LaunchSafModelManifestPicker : UiEffect
    data object LaunchSafModelOnnxPicker : UiEffect
    data object ShowDiscardRecordingDialog : UiEffect
}

// -----------------------------------------------------------------------------
// ActiveTakeLeaseRegistry (DD-6 §3: deterministic song_id -> take_id ordering)
// -----------------------------------------------------------------------------

/**
 * Synchronous, idempotent lease token safe to release from `ViewModel.onCleared()`.
 */
class LeaseToken internal constructor(
    val songId: String?,
    val takeId: String?,
    private val releaseAction: () -> Unit,
) : AutoCloseable {
    private val released = AtomicBoolean(false)

    val isClosed: Boolean
        get() = released.get()

    override fun close() {
        if (released.compareAndSet(false, true)) {
            releaseAction()
        }
    }
}

/**
 * Tracks active song/take leases to prevent cache eviction while a screen is active.
 * Always acquires locks in deterministic order: `song_id` -> `take_id`.
 */
class ActiveTakeLeaseRegistry(
    private val storageLeaseManager: ActiveTakeLeaseManager? = null,
) {
    private val lock = Any()
    private val songRefCounts = HashMap<String, Int>()
    private val takeRefCounts = HashMap<String, Int>()

    /**
     * Acquires a lease for [songId] (optional) and [takeId] (optional).
     * Always acquires `song_id` before `take_id` and mirrors active leases into [storageLeaseManager]
     * when wired so LRU eviction and cache maintenance never delete in-use files.
     */
    fun acquire(songId: String? = null, takeId: String? = null): LeaseToken {
        val normSong = songId?.takeIf { it.isNotBlank() }
        val normTake = takeId?.takeIf { it.isNotBlank() }

        val storageSongLease = normSong?.let { storageLeaseManager?.acquire(ActiveTakeLeaseManager.songKey(it)) }
        val storageTakeLease = normTake?.let { storageLeaseManager?.acquire(ActiveTakeLeaseManager.takeKey(it)) }

        synchronized(lock) {
            if (normSong != null) {
                songRefCounts[normSong] = (songRefCounts[normSong] ?: 0) + 1
            }
            if (normTake != null) {
                takeRefCounts[normTake] = (takeRefCounts[normTake] ?: 0) + 1
            }
        }

        return LeaseToken(songId = normSong, takeId = normTake) {
            try {
                synchronized(lock) {
                    if (normTake != null) {
                        val remaining = (takeRefCounts[normTake] ?: 0) - 1
                        if (remaining <= 0) takeRefCounts.remove(normTake) else takeRefCounts[normTake] = remaining
                    }
                    if (normSong != null) {
                        val remaining = (songRefCounts[normSong] ?: 0) - 1
                        if (remaining <= 0) songRefCounts.remove(normSong) else songRefCounts[normSong] = remaining
                    }
                }
            } finally {
                storageTakeLease?.close()
                storageSongLease?.close()
            }
        }
    }

    fun isSongLeased(songId: String): Boolean = synchronized(lock) {
        (songRefCounts[songId] ?: 0) > 0
    }

    fun isTakeLeased(takeId: String): Boolean = synchronized(lock) {
        (takeRefCounts[takeId] ?: 0) > 0
    }

    fun activeSongCount(): Int = synchronized(lock) { songRefCounts.size }

    fun activeTakeCount(): Int = synchronized(lock) { takeRefCounts.size }
}
