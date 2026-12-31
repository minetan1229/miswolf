package com.miswolf.app.ui.viewmodel

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.media.AudioFocusRequest
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.core.content.ContextCompat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.navigation.toRoute
import com.miswolf.app.MiswolfApplication
import com.miswolf.app.audio.AudioRouteSnapshot
import com.miswolf.app.audio.AudioSessionSystemObserver
import com.miswolf.app.diagnosis.CompareMixCalculator
import com.miswolf.app.diagnosis.DiagnosisAnalysisPipeline
import com.miswolf.app.diagnosis.PendingTakeAnalysisStore
import com.miswolf.app.diagnosis.PendingTakeCapture
import com.miswolf.app.diagnosis.TakeAnalysisOutcome
import com.miswolf.app.diagnosis.TakeAnalysisUseCase
import com.miswolf.app.diagnostics.DiagnosticRingLogger
import com.miswolf.app.diagnostics.MessageKeyResolver
import com.miswolf.app.karaoke.GuideNote as KaraokeGuideNote
import com.miswolf.app.karaoke.KaraokeGuideTrack
import com.miswolf.app.separation.AudioSeparationExclusivityCoordinator
import com.miswolf.app.separation.AudioStartResult
import com.miswolf.app.separation.InstalledModelInfo
import com.miswolf.app.separation.ModelImportManager
import com.miswolf.app.separation.ModelImportResult
import com.miswolf.app.separation.SeparationForegroundService
import com.miswolf.app.separation.SeparationJobEvent
import com.miswolf.app.ui.navigation.KaraokeRoute
import com.miswolf.app.ui.state.InstalledModelSummary
import com.miswolf.domain.contracts.BinaryParseResult
import com.miswolf.domain.contracts.ByteArrayBinaryReader
import com.miswolf.domain.contracts.ContractJson
import com.miswolf.domain.contracts.RefFeaturesBinaryParser
import com.miswolf.domain.contracts.SongMetaDto
import com.miswolf.app.karaoke.LrcParser
import com.miswolf.app.karaoke.LrcTrack
import com.miswolf.app.karaoke.SafAudioMetadata
import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.domain.contracts.CalibrationProfileDto
import com.miswolf.domain.contracts.VoiceBaselineDto
import com.miswolf.app.nativebridge.NativeAudioEngineGateway
import com.miswolf.app.nativebridge.RealtimePitchSlot
import com.miswolf.app.storage.ActiveTakeLeaseManager
import com.miswolf.app.storage.CacheMaintenanceController
import com.miswolf.app.storage.CalibrationProfile
import com.miswolf.app.storage.CalibrationProfileStore
import com.miswolf.app.storage.JsonFileAppPreferencesStore
import com.miswolf.app.storage.JsonFileLruIndexStore
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.StorageLruManager
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.components.DiagnosisWaveformHolder
import androidx.compose.ui.graphics.toArgb
import com.miswolf.app.ui.components.generateWaveformImageBitmap
import com.miswolf.app.ui.theme.MiswolfColors
import com.miswolf.app.ui.navigation.AbLoopClamp
import com.miswolf.app.ui.navigation.DiagnosisRoute
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.navigation.SingRoute
import com.miswolf.app.ui.state.ActiveTakeLeaseRegistry
import com.miswolf.app.ui.state.CalibrationPhase
import com.miswolf.app.ui.state.CalibrationPhaseStatus
import com.miswolf.app.ui.state.CalibrationUiEvent
import com.miswolf.app.ui.state.CalibrationUiState
import com.miswolf.app.ui.state.CompareMixPreset
import com.miswolf.app.ui.state.DiagnosisTab
import com.miswolf.app.ui.state.DiagnosisUiEvent
import com.miswolf.app.ui.state.DiagnosisUiState
import com.miswolf.app.ui.state.GrowthStateController
import com.miswolf.app.ui.state.GrowthUiEvent
import com.miswolf.app.ui.state.GrowthUiState
import com.miswolf.app.ui.state.HomeUiEvent
import com.miswolf.app.ui.state.HomeUiState
import com.miswolf.app.ui.state.KaraokeStateController
import com.miswolf.app.ui.state.KaraokeUiEvent
import com.miswolf.app.ui.state.KaraokeUiState
import com.miswolf.app.ui.state.LeaseToken
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.SeparationMiniBarAction
import com.miswolf.app.ui.state.SettingsStateController
import com.miswolf.app.ui.state.SettingsUiEvent
import com.miswolf.app.ui.state.SettingsUiState
import com.miswolf.app.ui.state.SingUiEvent
import com.miswolf.app.ui.state.SingUiState
import com.miswolf.app.ui.state.SongListItem
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.state.UiEffect
import com.miswolf.domain.contracts.DiagnosisSummaryDto
import com.miswolf.domain.contracts.ExtractedFeaturesDto
import com.miswolf.domain.contracts.FindingCategory
import com.miswolf.domain.contracts.FindingDto
import com.miswolf.domain.contracts.Tier0Status
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared process-local [ActiveTakeLeaseRegistry] used as the default ViewModel dependency.
 */
object MiswolfLeaseRegistryHolder {
    val shared: ActiveTakeLeaseRegistry = ActiveTakeLeaseRegistry()
}

private const val EVENT_POLL_INTERVAL_MS: Long = 75L
private const val SAMPLE_RATE_HZ: Int = 48_000
private const val FRAMES_PER_MS: Long = 48L
private const val STEP_BACK_MS: Long = 5_000L
private const val MIN_LATENCY_OFFSET_SAMPLES: Long = -48_000L
private const val MAX_LATENCY_OFFSET_SAMPLES: Long = 48_000L
private const val DEFAULT_TOTAL_DURATION_MS: Long = 60_000L
private const val HTDEMUCS_MIN_TOTAL_RAM_BYTES: Long = 5_500_000_000L
private const val HTDEMUCS_MIN_AVAIL_RAM_BYTES: Long = 1_400L * 1024L * 1024L

private fun formatOctaveShift(shift: Int): String = when {
    shift > 0 -> "+$shift"
    else -> shift.toString()
}

/**
 * Resolves display name, MIME type, and duration for an Android SAF audio [uri] on [Dispatchers.IO].
 */
suspend fun resolveSafAudioMetadata(context: Context, uri: Uri): SafAudioMetadata? = withContext(Dispatchers.IO) {
    runCatching {
        val resolver = context.contentResolver
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
            }
            ?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment
            ?: "audio"
        val mimeType = resolver.getType(uri)
        val retriever = MediaMetadataRetriever()
        val durationMs = try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } finally {
            runCatching { retriever.release() }
        }
        SafAudioMetadata(
            uri = uri.toString(),
            displayName = displayName,
            mimeType = mimeType,
            durationMs = durationMs,
        )
    }.getOrNull()
}

/**
 * Checks whether the current device meets the RAM requirements for the `htdemucs` model.
 */
fun isHtDemucsSupported(context: Context): Boolean {
    val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        ?: return false
    val memInfo = ActivityManager.MemoryInfo()
    activityManager.getMemoryInfo(memInfo)
    return memInfo.totalMem >= HTDEMUCS_MIN_TOTAL_RAM_BYTES &&
        memInfo.availMem >= HTDEMUCS_MIN_AVAIL_RAM_BYTES
}

// -----------------------------------------------------------------------------
// HomeViewModel
// -----------------------------------------------------------------------------

class HomeViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val takeSummaryRepository: TakeSummaryRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    constructor(savedStateHandle: SavedStateHandle) : this(
        savedStateHandle = savedStateHandle,
        takeSummaryRepository = null,
        ioDispatcher = Dispatchers.IO,
    )

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    private var refreshJob: Job? = null

    fun loadLatestSummary() {
        val repo = takeSummaryRepository ?: return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(ioDispatcher) {
            val latest = runCatching {
                repo.loadAllTakeRecords().maxByOrNull { it.summary.createdAtUtc }?.summary
            }.getOrNull()
            withContext(Dispatchers.Main.immediate) {
                refreshMetrics(lastTakeSummary = latest)
            }
        }
    }

    fun refreshMetrics(
        lastTakeSummary: DiagnosisSummaryDto? = null,
        quickSingSongs: List<SongListItem>? = null,
        needsCalibration: Boolean? = null,
    ) {
        _uiState.update { current ->
            current.copy(
                lastTakeSummary = lastTakeSummary ?: current.lastTakeSummary,
                quickSingSongs = quickSingSongs ?: current.quickSingSongs,
                needsCalibration = needsCalibration ?: current.needsCalibration,
            )
        }
        savedStateHandle[KEY_LAST_REFRESH_TS] = System.currentTimeMillis()
    }

    fun onEvent(event: HomeUiEvent) {
        when (event) {
            HomeUiEvent.ClickQuickStartSolo -> {
                _effects.trySend(UiEffect.NavigateTo(SingRoute(mode = SingMode.SOLO)))
            }

            HomeUiEvent.ClickOpenKaraokeTab -> {
                _effects.trySend(UiEffect.NavigateTo(KaraokeRoute))
            }

            is HomeUiEvent.ClickSong -> {
                _effects.trySend(
                    UiEffect.NavigateTo(
                        SingRoute(mode = SingMode.KARAOKE, songId = event.songId),
                    ),
                )
            }

            is HomeUiEvent.ClickLastTake -> {
                _effects.trySend(
                    UiEffect.NavigateTo(
                        DiagnosisRoute(
                            takeId = event.takeId,
                            mode = event.mode,
                            songId = event.songId,
                        ),
                    ),
                )
            }

            HomeUiEvent.ClickOpenSettings -> {
                DiagnosticRingLogger.shared.info(TAG, "Open settings requested")
            }

            HomeUiEvent.ClickOpenCalibration -> {
                DiagnosticRingLogger.shared.info(TAG, "Open calibration requested")
            }

            is HomeUiEvent.MiniBarAction -> {
                DiagnosticRingLogger.shared.info(TAG, "MiniBar action: ${event.action}")
            }
        }
    }

    companion object {
        private const val TAG = "HomeViewModel"
        private const val KEY_LAST_REFRESH_TS = "home_last_refresh_ts"

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                val container = MiswolfApplication.containerFrom(appContext)
                return HomeViewModel(
                    savedStateHandle = extras.createSavedStateHandle(),
                    takeSummaryRepository = container.takeSummaryRepository,
                ) as T
            }
        }
    }
}

// -----------------------------------------------------------------------------
// SingViewModel
// -----------------------------------------------------------------------------

class SingViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val gateway: AudioEngineGateway = NativeAudioEngineGateway(),
    private val leaseRegistry: ActiveTakeLeaseRegistry = MiswolfLeaseRegistryHolder.shared,
    private val logger: DiagnosticRingLogger = DiagnosticRingLogger.shared,
    private val storageLayout: MiswolfStorageLayout? = null,
    private val pendingTakeStore: PendingTakeAnalysisStore? = null,
    private val controlDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val cleanupScope: CoroutineScope? = null,
    private val calibrationStore: CalibrationProfileStore? = null,
    private val exclusivityCoordinator: AudioSeparationExclusivityCoordinator? = null,
) : ViewModel() {
    constructor(savedStateHandle: SavedStateHandle) : this(
        savedStateHandle = savedStateHandle,
        gateway = NativeAudioEngineGateway(),
        leaseRegistry = MiswolfLeaseRegistryHolder.shared,
        logger = DiagnosticRingLogger.shared,
        storageLayout = null,
        pendingTakeStore = null,
        controlDispatcher = Dispatchers.Main.immediate,
        cleanupScope = null,
        calibrationStore = null,
    )

    /**
     * High-frequency zero-allocation frame holder kept strictly outside `StateFlow`.
     */
    val frameState: SingCanvasFrameState = SingCanvasFrameState()

    private val resolver = MessageKeyResolver(logger)
    private val pollEventBuffer = IntArray(2)
    private val finalizeCounts = LongArray(4)
    private val finalizeRatios = FloatArray(6)

    @Volatile
    private var engineHandle: Long = 0L
    private val isCleared = AtomicBoolean(false)
    private val activeLease = AtomicReference<LeaseToken?>(null)
    private var eventPollJob: Job? = null
    private var loadLrcJob: Job? = null
    private var currentMediaFrame: Long = 0L
    private var lastEmittedErrorCode: Int = 0
    private var isUiStarted: Boolean = true

    @Volatile
    private var activeLrcTrack: LrcTrack? = null
    private var activeGuideTrack: KaraokeGuideTrack? = null

    @Volatile
    private var lastLyricLine: String? = null
    @Volatile
    private var activeCalibrationDto: CalibrationProfileDto? = null
    internal val sharedAudioFocusRequest = AtomicReference<AudioFocusRequest?>(null)

    private val route: SingRoute? = runCatching { savedStateHandle.toRoute<SingRoute>() }.getOrNull()
    private val initialMode: SingMode = route?.mode ?: readSavedMode()
    private val initialSongId: String? = route?.songId ?: savedStateHandle.get<String>(KEY_SONG_ID)
    private val initialFocusRuleId: String? = route?.focusRuleId ?: savedStateHandle.get<String>(KEY_FOCUS_RULE_ID)
    private val initialLoopStartMs: Long? = route?.loopStartMs ?: savedStateHandle.get<Long>(KEY_LOOP_START_MS)
    private val initialLoopEndMs: Long? = route?.loopEndMs ?: savedStateHandle.get<Long>(KEY_LOOP_END_MS)
    private val initialLoopRange: Pair<Long, Long>? =
        if (initialLoopStartMs != null && initialLoopEndMs != null && initialLoopEndMs > initialLoopStartMs) {
            initialLoopStartMs to initialLoopEndMs
        } else {
            null
        }
    private val initialOctaveShift: Int =
        (route?.octaveShift ?: savedStateHandle.get<Int>(KEY_OCTAVE_SHIFT) ?: 0).coerceIn(-2, 2)
    private var activeTakeId: String =
        savedStateHandle.get<String>(KEY_ACTIVE_TAKE_ID) ?: generateTakeId()
    private var activeUserPcmPath: String? = null
    private var recordingStartFrame: Long = 0L
    private var controlJob: Job? = null
    private val stoppingInProgress = AtomicBoolean(false)
    private val stopGeneration = AtomicLong(0L)
    private val startGeneration = AtomicLong(0L)
    @Volatile
    private var nativeRecordingActive: Boolean = false
    @Volatile
    private var activeRouteSnapshot: AudioRouteSnapshot? = null
    @Volatile
    private var audioFocusRequester: ((Boolean) -> Boolean)? = null
    @Volatile
    private var audioFocusAbandoner: (() -> Unit)? = null

    fun bindAudioFocusHandlers(
        requester: (exclusiveForRecording: Boolean) -> Boolean,
        abandoner: () -> Unit,
    ) {
        audioFocusRequester = requester
        audioFocusAbandoner = abandoner
    }

    fun clearAudioFocusHandlers() {
        audioFocusRequester = null
        audioFocusAbandoner = null
    }

    private val _uiState = MutableStateFlow(
        SingUiState(
            mode = initialMode,
            songTitle = savedStateHandle.get<String>(KEY_SONG_TITLE),
            showNuanceMarkers = savedStateHandle.get<Boolean>(KEY_SHOW_NUANCE) ?: true,
            octaveShift = initialOctaveShift,
            octaveShiftLabel = formatOctaveShift(initialOctaveShift),
            currentPageIndex = savedStateHandle.get<Int>(KEY_CURRENT_PAGE_INDEX) ?: 0,
            abLoopRangeMs = initialLoopRange,
            focusBannerRuleId = initialFocusRuleId,
        ),
    )
    val uiState: StateFlow<SingUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    init {
        if (initialMode == SingMode.KARAOKE && !initialSongId.isNullOrBlank()) {
            acquireLease()
            loadKaraokeAssets(initialSongId)
        }
    }

    fun setGuideTrack(track: KaraokeGuideTrack?) {
        activeGuideTrack = track
        frameState.setGuideTrack(track)
    }

    fun loadKaraokeAssets(songId: String) {
        val layout = storageLayout ?: return
        loadLrcJob?.cancel()
        loadLrcJob = viewModelScope.launch(Dispatchers.IO) {
            val lrcTrack = runCatching {
                val safeSongId = MiswolfStorageLayout.requireSafeSegment(songId, "songId")
                val songDir = layout.songDir(safeSongId)
                if (!songDir.isDirectory || Files.isSymbolicLink(songDir.toPath())) {
                    return@runCatching null
                }
                val lrcFile = File(songDir, LYRICS_LRC_FILE)
                if (!lrcFile.isFile || Files.isSymbolicLink(lrcFile.toPath())) {
                    return@runCatching null
                }
                val parsed = FileInputStream(lrcFile).use { stream ->
                    val buffer = ByteArray(LrcParser.MAX_LRC_BYTES + 1)
                    var total = 0
                    while (total < buffer.size) {
                        val read = stream.read(buffer, total, buffer.size - total)
                        if (read <= 0) break
                        total += read
                    }
                    if (total == 0 || total > LrcParser.MAX_LRC_BYTES) {
                        return@use null
                    }
                    LrcParser.parse(String(buffer, 0, total, Charsets.UTF_8))
                }
                if (parsed == null || parsed.isEmpty) null else parsed
            }.getOrNull()
            if (lrcTrack != null) {
                activeLrcTrack = lrcTrack
                lastLyricLine = null
            }

            val guideTrack = runCatching {
                val safeSongId = MiswolfStorageLayout.requireSafeSegment(songId, "songId")
                val refFile = layout.songRefFeaturesFile(safeSongId)
                if (!refFile.isFile || Files.isSymbolicLink(refFile.toPath())) {
                    return@runCatching null
                }
                val fileLen = refFile.length()
                if (fileLen <= 0L || fileLen > MAX_REF_FEATURES_BYTES) {
                    return@runCatching null
                }
                val bytes = refFile.readBytes()
                when (val parsed = RefFeaturesBinaryParser.parse(ByteArrayBinaryReader(bytes), RefFeaturesBinaryParser.SOURCE_MASK_REF, true)) {
                    is BinaryParseResult.Success -> {
                        val dto = parsed.features
                        val guideNotes = dto.guideNotes.map { n ->
                            KaraokeGuideNote(
                                startMs = n.startFrame * 10L,
                                endMs = n.endFrame * 10L,
                                medianMidi = n.medianMidiF32,
                            )
                        }
                        KaraokeGuideTrack.fromNotes(
                            notes = guideNotes,
                            tuningOffsetCent = dto.tuningOffsetCent,
                        )
                    }
                    is BinaryParseResult.Failure -> {
                        logger.warn(TAG, "Failed to parse ref_features.bin: ${parsed.reason}")
                        null
                    }
                }
            }.getOrNull()
            if (guideTrack != null) {
                withContext(Dispatchers.Main.immediate) {
                    setGuideTrack(guideTrack)
                    _uiState.update { it.copy(totalPages = guideTrack.pages.size) }
                }
            }
        }
    }

    fun loadLrcFromUri(context: Context, uri: Uri) {
        val appContext = context.applicationContext
        loadLrcJob?.cancel()
        loadLrcJob = viewModelScope.launch(Dispatchers.IO) {
            val parsed = runCatching {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    val buffer = ByteArray(LrcParser.MAX_LRC_BYTES + 1)
                    var total = 0
                    while (total < buffer.size) {
                        val read = stream.read(buffer, total, buffer.size - total)
                        if (read <= 0) break
                        total += read
                    }
                    if (total == 0 || total > LrcParser.MAX_LRC_BYTES) {
                        return@use null
                    }
                    LrcParser.parse(String(buffer, 0, total, Charsets.UTF_8))
                }
            }.getOrNull()
            if (parsed != null && !parsed.isEmpty) {
                activeLrcTrack = parsed
                lastLyricLine = null
                _effects.trySend(UiEffect.ShowSnackbar("歌詞を読み込みました"))
            } else {
                _effects.trySend(UiEffect.ShowSnackbar("有効な歌詞ファイル(.lrc)を読み込めませんでした"))
            }
        }
    }

    fun setUiStarted(started: Boolean) {
        isUiStarted = started
        if (started) {
            if (_uiState.value.isRecording && engineHandle != 0L) {
                startEventPolling()
            }
        } else {
            stopEventPolling()
        }
    }

    fun pollRealtimeFrame() {
        val handle = engineHandle
        val currentState = _uiState.value
        if (handle == 0L || !currentState.isRecording) return
        val rc = gateway.pollRealtimeFrame(handle, frameState.jniMediaFrame, frameState.jniPitch)
        if (rc < 0) {
            if (rc != lastEmittedErrorCode) {
                lastEmittedErrorCode = rc
                emitEngineError(rc)
            }
            return
        }
        if (rc == 0) return
        val mediaFramePos = frameState.jniMediaFrame[0]
        val dspFrameSeq = frameState.jniMediaFrame[1]
        val rawSmoothedF0 = frameState.jniPitch[RealtimePitchSlot.SMOOTHED_F0_MIDI]
        val smoothedF0Midi = if (rawSmoothedF0.isFinite()) rawSmoothedF0 else Float.NaN
        val voiced = frameState.jniPitch[RealtimePitchSlot.VOICED_FLAG] > 0.5f && smoothedF0Midi.isFinite()
        val clipping = frameState.jniPitch[RealtimePitchSlot.CLIPPING_FLAG] > 0.5f
        val discontinuity = frameState.jniPitch[RealtimePitchSlot.DISCONTINUITY_FLAG] > 0.5f
        currentMediaFrame = mediaFramePos
        val currentMs = mediaFramePos / FRAMES_PER_MS
        val guideTrack = activeGuideTrack
        val guideMidi = guideTrack?.findGuideMidiAt(currentMs) ?: Float.NaN
        val tuningOffsetCent = guideTrack?.tuningOffsetCent ?: 0.0f
        frameState.ingestRealtimeFrame(
            mediaFramePos = mediaFramePos,
            dspFrameSeq = dspFrameSeq,
            smoothedF0Midi = smoothedF0Midi,
            voiced = voiced,
            latencyOffsetSamples = activeCalibrationDto?.latencyOffsetSamples ?: 0L,
            guideMidi = guideMidi,
            tuningOffsetCent = tuningOffsetCent,
            octaveShift = currentState.octaveShift,
            clipping = clipping,
            discontinuity = discontinuity,
        )
        val lrcTrack = activeLrcTrack
        if (lrcTrack != null) {
            val displayMs = frameState.latestDisplayFrame / FRAMES_PER_MS
            val resolvedLine = lrcTrack.findLineAt(displayMs)
            if (resolvedLine != lastLyricLine) {
                lastLyricLine = resolvedLine
                _uiState.update { it.copy(currentLyricLine = resolvedLine) }
            }
        }
    }

    fun updateThermalLevel(level: ThermalLevel) {
        _uiState.update { it.copy(thermalWarning = level) }
    }

    fun seekToMs(positionMs: Long) {
        val clampedMs = positionMs.coerceAtLeast(0L)
        val targetFrame = clampedMs * FRAMES_PER_MS
        currentMediaFrame = targetFrame
        val handle = engineHandle
        if (handle != 0L) {
            viewModelScope.launch(controlDispatcher) {
                val status = gateway.seekMediaFrame(handle, targetFrame)
                if (status != MwStatus.OK) {
                    withContext(Dispatchers.Main.immediate) {
                        emitEngineError(status)
                    }
                }
            }
        }
    }

    fun onEvent(event: SingUiEvent) {
        when (event) {
            SingUiEvent.ToggleRecording -> {
                if (_uiState.value.isRecording) {
                    stopRecordingAndNavigate()
                } else {
                    startRecording()
                }
            }

            SingUiEvent.ClickStepBack -> {
                val currentMs = currentMediaFrame / FRAMES_PER_MS
                seekToMs((currentMs - STEP_BACK_MS).coerceAtLeast(0L))
            }

            SingUiEvent.ToggleAbLoop -> {
                val nextRange = if (_uiState.value.abLoopRangeMs != null) {
                    null
                } else {
                    val startMs = (currentMediaFrame / FRAMES_PER_MS).coerceAtLeast(0L)
                    startMs to (startMs + STEP_BACK_MS)
                }
                persistLoopRange(nextRange)
                _uiState.update { it.copy(abLoopRangeMs = nextRange) }
            }

            SingUiEvent.ClearAbLoop -> {
                persistLoopRange(null)
                _uiState.update { it.copy(abLoopRangeMs = null) }
            }

            SingUiEvent.ToggleNuanceMarkers -> {
                val next = !_uiState.value.showNuanceMarkers
                savedStateHandle[KEY_SHOW_NUANCE] = next
                _uiState.update { it.copy(showNuanceMarkers = next) }
            }

            SingUiEvent.CycleOctaveShift -> {
                val next = if (_uiState.value.octaveShift >= 2) -2 else _uiState.value.octaveShift + 1
                savedStateHandle[KEY_OCTAVE_SHIFT] = next
                _uiState.update {
                    it.copy(
                        octaveShift = next,
                        octaveShiftLabel = formatOctaveShift(next),
                    )
                }
            }

            is SingUiEvent.SelectPage -> {
                val total = _uiState.value.totalPages
                val clamped = if (total > 0) event.index.coerceIn(0, total - 1) else event.index.coerceAtLeast(0)
                savedStateHandle[KEY_CURRENT_PAGE_INDEX] = clamped
                _uiState.update { it.copy(currentPageIndex = clamped) }
            }

            SingUiEvent.ClickBack -> {
                if (_uiState.value.isRecording) {
                    _effects.trySend(UiEffect.ShowDiscardRecordingDialog)
                } else {
                    stopEventPolling()
                    releaseLeaseSynchronously()
                    _effects.trySend(UiEffect.NavigateBack)
                }
            }

            SingUiEvent.ConfirmDiscardOnBack -> {
                val alreadyStopping = !stoppingInProgress.compareAndSet(false, true)
                val myGen = if (!alreadyStopping) stopGeneration.incrementAndGet() else -1L
                startGeneration.incrementAndGet()
                controlJob?.cancel()
                controlJob = null
                stopEventPolling()
                val handle = engineHandle
                val wasRecording = _uiState.value.isRecording || nativeRecordingActive
                nativeRecordingActive = false
                activeUserPcmPath = null
                activeCalibrationDto = null
                audioFocusAbandoner?.invoke()
                _uiState.update { it.copy(isRecording = false) }
                if (!alreadyStopping) {
                    if (wasRecording && handle != 0L) {
                        val scope = cleanupScope
                        if (scope != null) {
                            scope.launch(NonCancellable + controlDispatcher) {
                                try {
                                    gateway.stopAndFinalize(handle, LongArray(4), FloatArray(6))
                                    releaseLeaseSynchronously()
                                    exclusivityCoordinator?.onAudioStopped()
                                } finally {
                                    if (stopGeneration.get() == myGen) {
                                        stoppingInProgress.set(false)
                                    }
                                }
                            }
                        } else {
                            try {
                                gateway.stopAndFinalize(handle, LongArray(4), FloatArray(6))
                                releaseLeaseSynchronously()
                                exclusivityCoordinator?.let { coord ->
                                    viewModelScope.launch(NonCancellable) { coord.onAudioStopped() }
                                }
                            } finally {
                                if (stopGeneration.get() == myGen) {
                                    stoppingInProgress.set(false)
                                }
                            }
                        }
                    } else {
                        releaseLeaseSynchronously()
                        if (stopGeneration.get() == myGen) {
                            stoppingInProgress.set(false)
                        }
                        exclusivityCoordinator?.let { coord ->
                            (cleanupScope ?: viewModelScope).launch(NonCancellable) {
                                coord.onAudioStopped()
                            }
                        }
                    }
                }
                _effects.trySend(UiEffect.NavigateBack)
            }

            SingUiEvent.DismissBtMicWarning -> {
                _uiState.update { it.copy(btMicWarning = false) }
            }

            SingUiEvent.DismissAudioError -> {
                _uiState.update { it.copy(audioError = null) }
            }
        }
    }

    private fun startRecording() {
        frameState.reset()
        activeTakeId = generateTakeId()
        savedStateHandle[KEY_ACTIVE_TAKE_ID] = activeTakeId
        acquireLease()

        val mode = _uiState.value.mode
        val startFrame = (_uiState.value.abLoopRangeMs?.first ?: 0L) * FRAMES_PER_MS
        recordingStartFrame = startFrame
        val takeIdSnapshot = activeTakeId

        val focusGranted = audioFocusRequester?.invoke(true) ?: true
        if (!focusGranted) {
            releaseLeaseSynchronously()
            _effects.trySend(UiEffect.ShowSnackbar("他アプリが音声を使用中のため録音を開始できません"))
            return
        }

        val routeSnapForLoad = activeRouteSnapshot
        val myStartGen = startGeneration.incrementAndGet()
        controlJob?.cancel()
        controlJob = viewModelScope.launch {
            val coord = exclusivityCoordinator
            var audioStarted = false
            var nativeStartedHandle = 0L
            var recordingCommitted = false
            try {
                if (coord != null) {
                    val audioStart = coord.requestStartAudio()
                    if (audioStart is AudioStartResult.BusyPausing) {
                        withContext(Dispatchers.Main.immediate) {
                            audioFocusAbandoner?.invoke()
                            releaseLeaseSynchronously()
                            _effects.trySend(
                                UiEffect.ShowSnackbar("音源分離を一時停止中です。完了後に再試行してください"),
                            )
                        }
                        return@launch
                    }
                    audioStarted = true
                }
                val loadedProfile = if (routeSnapForLoad != null && calibrationStore != null) {
                    withContext(Dispatchers.IO) {
                        runCatching { calibrationStore.load(routeSnapForLoad.compositeRouteKey()) }.getOrNull()
                    }
                } else {
                    null
                }
                withContext(controlDispatcher) {
                    if (isCleared.get()) return@withContext
                    if (engineHandle == 0L) {
                        val created = gateway.create(SAMPLE_RATE_HZ)
                        if (isCleared.get()) {
                            if (created != 0L) gateway.destroy(created)
                            return@withContext
                        }
                        engineHandle = created
                    }
                    activeCalibrationDto = loadedProfile?.toDto(SAMPLE_RATE_HZ)
                    if (engineHandle != 0L && loadedProfile != null) {
                        gateway.applyCalibration(
                            handle = engineHandle,
                            noiseFloorDbfs = loadedProfile.noiseFloorDbfs,
                            latencyOffsetSamples = loadedProfile.latencyOffsetSamples(SAMPLE_RATE_HZ),
                        )
                    }
                    var resolvedUserPath: String? = null
                    val status = if (engineHandle != 0L) {
                        when (mode) {
                            SingMode.SOLO -> {
                                val userPcmPath = runCatching {
                                    val safeTakeId = MiswolfStorageLayout.requireSafeSegment(takeIdSnapshot, "takeId")
                                    val pcmFile = storageLayout?.soloTakeUserPcmFile(safeTakeId)
                                    pcmFile?.parentFile?.mkdirs()
                                    pcmFile?.path ?: "take_$safeTakeId.pcm"
                                }.getOrNull()
                                if (userPcmPath != null) {
                                    resolvedUserPath = userPcmPath
                                    gateway.startSolo(engineHandle, userPcmPath)
                                } else {
                                    MwStatus.ERR_INVALID_ARG
                                }
                            }
                            SingMode.KARAOKE -> {
                                val resolvedPaths = runCatching {
                                    val safeSongId = MiswolfStorageLayout.requireSafeSegment(
                                        initialSongId.orEmpty(),
                                        "songId",
                                    )
                                    val safeTakeId = MiswolfStorageLayout.requireSafeSegment(takeIdSnapshot, "takeId")
                                    val layout = storageLayout
                                    if (layout != null) {
                                        val userFile = layout.takeUserPcmFile(safeSongId, safeTakeId)
                                        userFile.parentFile?.mkdirs()
                                        Triple(
                                            layout.songInstFile(safeSongId).path,
                                            layout.songRefVocalFile(safeSongId).path,
                                            userFile.path,
                                        )
                                    } else {
                                        Triple(
                                            "song_${safeSongId}_inst.pcm",
                                            "song_${safeSongId}_vocal.pcm",
                                            "take_$safeTakeId.pcm",
                                        )
                                    }
                                }.getOrNull()
                                if (resolvedPaths != null) {
                                    resolvedUserPath = resolvedPaths.third
                                    gateway.startKaraoke(
                                        handle = engineHandle,
                                        instPcmPath = resolvedPaths.first,
                                        refVocalPcmPath = resolvedPaths.second,
                                        outUserPcmPath = resolvedPaths.third,
                                        startMediaFrame = startFrame,
                                    )
                                } else {
                                    MwStatus.ERR_INVALID_ARG
                                }
                            }
                        }
                    } else {
                        MwStatus.ERR_AUDIO_OPEN_FAILED
                    }

                    if (status == MwStatus.OK) {
                        nativeStartedHandle = engineHandle
                        nativeRecordingActive = true
                    }

                    withContext(Dispatchers.Main.immediate) {
                        if (status != MwStatus.OK) {
                            nativeRecordingActive = false
                            activeUserPcmPath = null
                            activeCalibrationDto = null
                            emitEngineError(status)
                            return@withContext
                        }
                        recordingCommitted = true
                        activeUserPcmPath = resolvedUserPath
                        currentMediaFrame = startFrame
                        lastEmittedErrorCode = 0
                        _uiState.update { it.copy(isRecording = true, audioError = null) }
                        if (isUiStarted) {
                            startEventPolling()
                        }
                    }
                }
            } finally {
                if (!recordingCommitted) {
                    if (nativeStartedHandle != 0L && engineHandle == nativeStartedHandle && !isCleared.get()) {
                        withContext(NonCancellable + controlDispatcher) {
                            gateway.stopAndFinalize(nativeStartedHandle, LongArray(4), FloatArray(6))
                        }
                    }
                    if (startGeneration.get() == myStartGen) {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            nativeRecordingActive = false
                            activeUserPcmPath = null
                            activeCalibrationDto = null
                            audioFocusAbandoner?.invoke()
                            releaseLeaseSynchronously()
                        }
                        if (audioStarted) {
                            withContext(NonCancellable) {
                                coord?.onAudioStopped()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun stopRecordingAndNavigate() {
        if (!stoppingInProgress.compareAndSet(false, true)) return
        val myGen = stopGeneration.incrementAndGet()
        stopEventPolling()
        val takeIdSnapshot = activeTakeId
        val modeSnapshot = _uiState.value.mode
        val songIdSnapshot = initialSongId
        val userPcmPathSnapshot = activeUserPcmPath
        val btMicSnapshot = _uiState.value.btMicWarning
        val startFrameSnapshot = recordingStartFrame
        val calibrationSnapshot = activeCalibrationDto

        startGeneration.incrementAndGet()
        controlJob?.cancel()
        controlJob = viewModelScope.launch(controlDispatcher) {
            var cleanedUp = false
            try {
                val countsSnapshot = LongArray(4)
                val ratiosSnapshot = FloatArray(6)
                val handle = engineHandle
                val status = if (handle != 0L) {
                    gateway.stopAndFinalize(handle, countsSnapshot, ratiosSnapshot)
                } else {
                    MwStatus.OK
                }
                nativeRecordingActive = false
                if (status == MwStatus.OK && userPcmPathSnapshot != null) {
                    pendingTakeStore?.put(
                        PendingTakeCapture(
                            takeId = takeIdSnapshot,
                            mode = modeSnapshot,
                            songId = songIdSnapshot,
                            userPcmPath = userPcmPathSnapshot,
                            takeStartMediaFrame = startFrameSnapshot,
                            recordedSamples = countsSnapshot[0],
                            discontinuitySamples = countsSnapshot[1],
                            nonFiniteCount = countsSnapshot[2],
                            voicedDurationMs = countsSnapshot[3],
                            rawClipRatio = ratiosSnapshot[0],
                            clipRatioVoiced = ratiosSnapshot[1],
                            agcSuspected = ratiosSnapshot[2] > 0.5f,
                            hpfSuspected = ratiosSnapshot[3] > 0.5f,
                            noiseFloorDbfs = ratiosSnapshot[4],
                            floorClampRatio = ratiosSnapshot[5],
                            isBtMic = btMicSnapshot,
                            calibration = calibrationSnapshot,
                        ),
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    activeUserPcmPath = null
                    activeCalibrationDto = null
                    audioFocusAbandoner?.invoke()
                    releaseLeaseSynchronously()
                    _uiState.update { it.copy(isRecording = false) }
                    exclusivityCoordinator?.let { coord ->
                        (cleanupScope ?: viewModelScope).launch { coord.onAudioStopped() }
                    }
                    cleanedUp = true
                    if (stopGeneration.get() == myGen) {
                        stoppingInProgress.set(false)
                    }
                    if (status != MwStatus.OK) {
                        emitEngineError(status)
                        return@withContext
                    }
                    _effects.trySend(
                        UiEffect.NavigateTo(
                            DiagnosisRoute(
                                takeId = takeIdSnapshot,
                                mode = modeSnapshot,
                                songId = songIdSnapshot,
                            ),
                        ),
                    )
                }
            } finally {
                if (!cleanedUp) {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        activeUserPcmPath = null
                        activeCalibrationDto = null
                        audioFocusAbandoner?.invoke()
                        releaseLeaseSynchronously()
                        _uiState.update { it.copy(isRecording = false) }
                        exclusivityCoordinator?.let { coord ->
                            (cleanupScope ?: viewModelScope).launch(NonCancellable) {
                                coord.onAudioStopped()
                            }
                        }
                    }
                }
                if (stopGeneration.get() == myGen) {
                    stoppingInProgress.set(false)
                }
            }
        }
    }

    /**
     * Stops an active recording cleanly due to backgrounding (SOLO onStop), audio focus loss,
     * or ACTION_AUDIO_BECOMING_NOISY without navigating to Diagnosis.
     */
    fun stopRecordingOnBackgroundOrInterrupt(reason: String) {
        if (!_uiState.value.isRecording && controlJob?.isActive != true) return
        if (!stoppingInProgress.compareAndSet(false, true)) return
        val myGen = stopGeneration.incrementAndGet()
        startGeneration.incrementAndGet()
        stopEventPolling()
        controlJob?.cancel()
        controlJob = viewModelScope.launch(controlDispatcher) {
            var cleanedUp = false
            try {
                val handle = engineHandle
                val status = if (handle != 0L) {
                    gateway.stopAndFinalize(handle, LongArray(4), FloatArray(6))
                } else {
                    MwStatus.OK
                }
                nativeRecordingActive = false
                if (status != MwStatus.OK) {
                    logger.warn(TAG, "stopRecordingOnBackgroundOrInterrupt stopAndFinalize failed: $status")
                }
                withContext(Dispatchers.Main.immediate) {
                    activeUserPcmPath = null
                    activeCalibrationDto = null
                    audioFocusAbandoner?.invoke()
                    releaseLeaseSynchronously()
                    _uiState.update { it.copy(isRecording = false) }
                    exclusivityCoordinator?.let { coord ->
                        (cleanupScope ?: viewModelScope).launch { coord.onAudioStopped() }
                    }
                    cleanedUp = true
                    if (stopGeneration.get() == myGen) {
                        stoppingInProgress.set(false)
                    }
                    _effects.trySend(UiEffect.ShowSnackbar(reason))
                }
            } finally {
                if (!cleanedUp) {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        activeUserPcmPath = null
                        activeCalibrationDto = null
                        audioFocusAbandoner?.invoke()
                        releaseLeaseSynchronously()
                        _uiState.update { it.copy(isRecording = false) }
                        exclusivityCoordinator?.let { coord ->
                            (cleanupScope ?: viewModelScope).launch(NonCancellable) {
                                coord.onAudioStopped()
                            }
                        }
                    }
                }
                if (stopGeneration.get() == myGen) {
                    stoppingInProgress.set(false)
                }
            }
        }
    }

    /**
     * Handles debounced audio route changes: updates BT HFP warning and checks saved calibration profile.
     */
    fun onAudioRouteChanged(snapshot: AudioRouteSnapshot) {
        val previous = activeRouteSnapshot
        activeRouteSnapshot = snapshot
        _uiState.update { it.copy(btMicWarning = snapshot.isBtMic) }
        val store = calibrationStore ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val profile = runCatching { store.load(snapshot.compositeRouteKey()) }.getOrNull()
            activeCalibrationDto = profile?.toDto(SAMPLE_RATE_HZ)
            if (profile != null) {
                withContext(controlDispatcher) {
                    val handle = engineHandle
                    if (!isCleared.get() && handle != 0L) {
                        gateway.applyCalibration(
                            handle = handle,
                            noiseFloorDbfs = profile.noiseFloorDbfs,
                            latencyOffsetSamples = profile.latencyOffsetSamples(SAMPLE_RATE_HZ),
                        )
                    }
                }
            } else if (previous != null && previous.compositeRouteKey() != snapshot.compositeRouteKey()) {
                _effects.trySend(
                    UiEffect.ShowSnackbar("音声デバイスが切り替わりました。精度向上のため再キャリブレーションをおすすめします。"),
                )
            }
        }
    }

    private fun startEventPolling() {
        stopEventPolling()
        eventPollJob = viewModelScope.launch {
            while (isActive) {
                if (engineHandle != 0L) {
                    val rc = gateway.pollEngineEvent(engineHandle, pollEventBuffer)
                    when {
                        rc == 1 -> {
                            val ev = pollEventBuffer[0]
                            pollEventBuffer[0] = 0
                            if (ev == MwStatus.OK) {
                                if (_uiState.value.isRecording) {
                                    stopRecordingAndNavigate()
                                }
                                break
                            } else if (ev != lastEmittedErrorCode) {
                                lastEmittedErrorCode = ev
                                emitEngineError(ev)
                            }
                        }
                        rc < 0 -> {
                            if (rc != lastEmittedErrorCode) {
                                lastEmittedErrorCode = rc
                                emitEngineError(rc)
                            }
                        }
                    }
                }
                delay(EVENT_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopEventPolling() {
        eventPollJob?.cancel()
        eventPollJob = null
    }

    private fun emitEngineError(statusCode: Int) {
        val hint = resolver.recoveryHintForStatus(statusCode)
        logger.warn(TAG, "Audio engine error $statusCode: $hint")
        _uiState.update { it.copy(audioError = statusCode) }
        _effects.trySend(UiEffect.ShowSnackbar(hint))
    }

    private fun acquireLease() {
        val newLease = leaseRegistry.acquire(songId = initialSongId, takeId = activeTakeId)
        activeLease.getAndSet(newLease)?.close()
    }

    private fun releaseLeaseSynchronously() {
        activeLease.getAndSet(null)?.close()
    }

    private fun persistLoopRange(range: Pair<Long, Long>?) {
        savedStateHandle[KEY_LOOP_START_MS] = range?.first
        savedStateHandle[KEY_LOOP_END_MS] = range?.second
    }

    private fun readSavedMode(): SingMode {
        val raw = savedStateHandle.get<String>(KEY_MODE) ?: return SingMode.SOLO
        return runCatching { SingMode.valueOf(raw) }.getOrDefault(SingMode.SOLO)
    }

    private fun generateTakeId(): String = UUID.randomUUID().toString()

    override fun onCleared() {
        isCleared.set(true)
        loadLrcJob?.cancel()
        loadLrcJob = null
        startGeneration.incrementAndGet()
        controlJob?.cancel()
        controlJob = null
        stopEventPolling()
        audioFocusAbandoner?.invoke()
        val handleToDestroy = engineHandle
        engineHandle = 0L
        val wasRecording = _uiState.value.isRecording || nativeRecordingActive
        nativeRecordingActive = false
        val coord = exclusivityCoordinator
        if (handleToDestroy != 0L) {
            val scope = cleanupScope
            if (scope != null) {
                scope.launch(NonCancellable + controlDispatcher) {
                    if (wasRecording) {
                        gateway.stopAndFinalize(handleToDestroy, LongArray(4), FloatArray(6))
                    }
                    gateway.destroy(handleToDestroy)
                    releaseLeaseSynchronously()
                    coord?.onAudioStopped()
                }
            } else {
                if (wasRecording) {
                    gateway.stopAndFinalize(handleToDestroy, LongArray(4), FloatArray(6))
                }
                gateway.destroy(handleToDestroy)
                releaseLeaseSynchronously()
                coord?.let { c -> viewModelScope.launch(NonCancellable) { c.onAudioStopped() } }
            }
        } else {
            releaseLeaseSynchronously()
            coord?.let { c ->
                (cleanupScope ?: viewModelScope).launch(NonCancellable) { c.onAudioStopped() }
            }
        }
        super.onCleared()
    }

    companion object {
        private const val TAG = "SingViewModel"
        private const val LYRICS_LRC_FILE = "lyrics.lrc"
        private const val MAX_REF_FEATURES_BYTES = RefFeaturesBinaryParser.MAX_BINARY_BYTES.toLong()
        const val KEY_MODE = "mode"
        const val KEY_SONG_ID = "songId"
        const val KEY_SONG_TITLE = "songTitle"
        const val KEY_FOCUS_RULE_ID = "focusRuleId"
        const val KEY_LOOP_START_MS = "loopStartMs"
        const val KEY_LOOP_END_MS = "loopEndMs"
        const val KEY_OCTAVE_SHIFT = "octaveShift"
        const val KEY_SHOW_NUANCE = "showNuanceMarkers"
        const val KEY_CURRENT_PAGE_INDEX = "currentPageIndex"
        const val KEY_ACTIVE_TAKE_ID = "activeTakeId"

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                val container = MiswolfApplication.containerFrom(appContext)
                return SingViewModel(
                    savedStateHandle = extras.createSavedStateHandle(),
                    gateway = container.audioGateway,
                    leaseRegistry = container.leaseRegistry,
                    storageLayout = container.storageLayout,
                    pendingTakeStore = container.pendingTakeAnalysisStore,
                    controlDispatcher = container.audioControlDispatcher,
                    cleanupScope = container.appScope,
                    calibrationStore = container.calibrationProfileStore,
                    exclusivityCoordinator = container.exclusivityCoordinator,
                ) as T
            }
        }
    }
}

// -----------------------------------------------------------------------------
// DiagnosisViewModel
// -----------------------------------------------------------------------------

class DiagnosisViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val gateway: AudioEngineGateway = NativeAudioEngineGateway(),
    private val leaseRegistry: ActiveTakeLeaseRegistry = MiswolfLeaseRegistryHolder.shared,
    private val logger: DiagnosticRingLogger = DiagnosticRingLogger.shared,
    private val storageLayout: MiswolfStorageLayout? = null,
    private val takeSummaryRepository: TakeSummaryRepository? = storageLayout?.let { TakeSummaryRepository(it) },
    private val takeAnalysisUseCase: TakeAnalysisUseCase? = null,
    private val controlDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val cleanupScope: CoroutineScope? = null,
    private val exclusivityCoordinator: AudioSeparationExclusivityCoordinator? = null,
) : ViewModel() {
    constructor(savedStateHandle: SavedStateHandle) : this(
        savedStateHandle = savedStateHandle,
        gateway = NativeAudioEngineGateway(),
        leaseRegistry = MiswolfLeaseRegistryHolder.shared,
        logger = DiagnosticRingLogger.shared,
        storageLayout = null,
        takeSummaryRepository = null,
        takeAnalysisUseCase = null,
        controlDispatcher = Dispatchers.Main.immediate,
        cleanupScope = null,
    )

    /**
     * Draw-phase-only waveform state holder kept strictly outside `StateFlow`.
     */
    val waveformHolder: DiagnosisWaveformHolder = DiagnosisWaveformHolder()

    private val resolver = MessageKeyResolver(logger)
    private val analysisPipeline = DiagnosisAnalysisPipeline()
    private val pollEventBuffer = IntArray(2)
    private val stopCounts = LongArray(4)
    private val stopRatios = FloatArray(6)
    private var refRmsDbfs: Float = Float.NaN
    private var userRmsDbfs: Float = Float.NaN

    private val route: DiagnosisRoute? = runCatching { savedStateHandle.toRoute<DiagnosisRoute>() }.getOrNull()
    private val takeId: String = route?.takeId ?: savedStateHandle.get<String>(KEY_TAKE_ID).orEmpty()
    private val mode: SingMode = route?.mode ?: readSavedMode()
    private val songId: String? = route?.songId ?: savedStateHandle.get<String>(KEY_SONG_ID)

    @Volatile
    private var engineHandle: Long = 0L
    private val isCleared = AtomicBoolean(false)
    private val activeLease = AtomicReference<LeaseToken?>(null)
    private var eventPollJob: Job? = null
    private var analysisJob: Job? = null
    private var loadPersistedSummaryJob: Job? = null
    private var totalDurationMs: Long = DEFAULT_TOTAL_DURATION_MS
    private var takeStartMediaFrame: Long = 0L
    private val handleLifecycleLock = Any()
    private var analysisInFlight: Boolean = false
    private var deferredDestroyHandle: Long = 0L
    private var controlJob: Job? = null
    private val playbackGeneration = AtomicLong(0L)
    internal val sharedAudioFocusRequest = AtomicReference<AudioFocusRequest?>(null)
    private var audioFocusRequester: ((exclusive: Boolean) -> Boolean)? = null
    private var audioFocusAbandoner: (() -> Unit)? = null
    private var isAbLoopPlaying: Boolean = false
    private var lastEmittedErrorCode: Int = 0
    private var isUiStarted: Boolean = true

    fun bindAudioFocusHandlers(
        requester: (exclusive: Boolean) -> Boolean,
        abandoner: () -> Unit,
    ) {
        audioFocusRequester = requester
        audioFocusAbandoner = abandoner
    }

    fun clearAudioFocusHandlers() {
        audioFocusRequester = null
        audioFocusAbandoner = null
    }

    fun stopPlaybackOnInterrupt(reason: String) {
        val ready = _uiState.value as? DiagnosisUiState.Ready
        if (ready?.isPlaying != true && controlJob?.isActive != true) return
        stopPlaybackIfActive()
        updateReady { it.copy(isPlaying = false) }
        _effects.trySend(UiEffect.ShowSnackbar(reason))
    }

    private val _uiState = MutableStateFlow<DiagnosisUiState>(
        DiagnosisUiState.LoadingSkeleton(takeId = takeId, mode = mode),
    )
    val uiState: StateFlow<DiagnosisUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    init {
        acquireLease()
        if (takeId.isNotBlank() && (takeSummaryRepository != null || takeAnalysisUseCase != null)) {
            loadPersistedSummaryJob = viewModelScope.launch(Dispatchers.IO) {
                val record = takeSummaryRepository?.let { repo ->
                    runCatching {
                        repo.loadSummary(takeId = takeId, mode = mode, songId = songId)
                    }.getOrNull()
                }
                if (record != null) {
                    val savedDurationMs = resolveSavedTakeDurationMs(record.summary)
                    withContext(Dispatchers.Main.immediate) {
                        applyLoadedSummary(
                            summary = record.summary,
                            totalDurationMs = savedDurationMs,
                            hasUserPcm = record.hasPcmAudio,
                            hasSongAudio = record.hasSongAudio,
                        )
                    }
                    return@launch
                }

                val useCase = takeAnalysisUseCase ?: return@launch
                val readyHandle = withContext(controlDispatcher) {
                    if (isCleared.get()) {
                        return@withContext 0L
                    }
                    if (engineHandle == 0L) {
                        val created = gateway.create(SAMPLE_RATE_HZ)
                        if (isCleared.get()) {
                            if (created != 0L) gateway.destroy(created)
                            return@withContext 0L
                        }
                        engineHandle = created
                    }
                    engineHandle
                }
                if (isCleared.get()) return@launch
                val acquiredForAnalysis = synchronized(handleLifecycleLock) {
                    if (isCleared.get() || readyHandle == 0L || engineHandle != readyHandle) {
                        false
                    } else {
                        analysisInFlight = true
                        true
                    }
                }
                val outcome = if (!acquiredForAnalysis) {
                    if (isCleared.get()) return@launch
                    TakeAnalysisOutcome.Failure(
                        statusCode = MwStatus.ERR_AUDIO_OPEN_FAILED,
                        message = "オーディオエンジンの初期化に失敗しました。",
                    )
                } else {
                    try {
                        withContext(Dispatchers.IO) {
                            useCase.analyzePendingTake(
                                takeId = takeId,
                                mode = mode,
                                songId = songId,
                                engineHandle = readyHandle,
                            )
                        }
                    } finally {
                        val handleToDestroyLater = synchronized(handleLifecycleLock) {
                            analysisInFlight = false
                            val pending = deferredDestroyHandle
                            deferredDestroyHandle = 0L
                            pending
                        }
                        if (handleToDestroyLater != 0L) {
                            destroyHandleAndReleaseLease(handleToDestroyLater)
                        }
                    }
                }
                val renderedWaveform = if (outcome is TakeAnalysisOutcome.Success && outcome.result.waveformPeaks.isNotEmpty()) {
                    withContext(Dispatchers.Default) {
                        runCatching {
                            val palette = MiswolfColors()
                            generateWaveformImageBitmap(
                                peaks = outcome.result.waveformPeaks,
                                width = 1024,
                                height = 128,
                                barColorArgb = palette.brand.toArgb(),
                                bgColorArgb = palette.surface.toArgb(),
                            )
                        }.getOrNull()
                    }
                } else {
                    null
                }
                withContext(Dispatchers.Main.immediate) {
                    if (_uiState.value !is DiagnosisUiState.LoadingSkeleton) return@withContext
                    when (outcome) {
                        is TakeAnalysisOutcome.Success -> {
                            if (renderedWaveform != null) {
                                waveformHolder.waveformBitmap.value = renderedWaveform
                            }
                            applyLoadedSummary(
                                summary = outcome.result.summary,
                                totalDurationMs = outcome.totalDurationMs,
                                hasUserPcm = outcome.hasUserPcm,
                                hasSongAudio = outcome.hasSongAudio,
                            )
                        }
                        is TakeAnalysisOutcome.Failure -> {
                            val hint = outcome.message.ifBlank { resolver.recoveryHintForStatus(outcome.statusCode) }
                            emitError(outcome.statusCode)
                            _uiState.value = DiagnosisUiState.Error(
                                statusCode = outcome.statusCode,
                                actionHint = hint,
                                canRetry = true,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun resolveSavedTakeDurationMs(summary: DiagnosisSummaryDto): Long {
        val layout = storageLayout
        if (layout != null) {
            val pcmDurationMs = runCatching {
                val safeTakeId = MiswolfStorageLayout.requireSafeSegment(takeId, "takeId")
                val pcmFile = if (mode == SingMode.KARAOKE && !songId.isNullOrBlank()) {
                    val safeSongId = MiswolfStorageLayout.requireSafeSegment(songId, "songId")
                    layout.takeUserPcmFile(safeSongId, safeTakeId)
                } else {
                    layout.soloTakeUserPcmFile(safeTakeId)
                }
                val bytes = if (pcmFile.isFile) pcmFile.length() else 0L
                val samples = bytes / 2L
                if (samples > 0L) (samples / FRAMES_PER_MS).coerceAtLeast(1L) else null
            }.getOrNull()
            if (pcmDurationMs != null) {
                return pcmDurationMs
            }
        }
        return summary.soloMetrics.voicedDurationMs.takeIf { it > 0L } ?: DEFAULT_TOTAL_DURATION_MS
    }

    private fun applyLoadedSummary(
        summary: DiagnosisSummaryDto,
        totalDurationMs: Long,
        hasUserPcm: Boolean,
        hasSongAudio: Boolean,
    ) {
        if (_uiState.value !is DiagnosisUiState.LoadingSkeleton) return
        val rejectReason = summary.tier0RejectReason
        if (summary.tier0Status == Tier0Status.REJECT && rejectReason != null) {
            _uiState.value = DiagnosisUiState.Tier0Rejected(
                rejectReason = rejectReason,
                actionHint = resolver.rejectGuidanceForReason(rejectReason).second,
            )
        } else {
            if (savedStateHandle.get<Int>(KEY_OCTAVE_SHIFT) == null) {
                savedStateHandle[KEY_OCTAVE_SHIFT] = summary.octaveShift
            }
            setReadySummary(
                summary = summary,
                totalDurationMs = totalDurationMs,
                hasUserPcm = hasUserPcm,
                hasSongAudio = hasSongAudio,
            )
        }
    }

    fun setUiStarted(started: Boolean) {
        isUiStarted = started
        if (started) {
            val current = _uiState.value
            if (current is DiagnosisUiState.Ready && current.isPlaying && engineHandle != 0L) {
                startEventPolling()
            }
        } else {
            stopEventPolling()
        }
    }

    fun setReadySummary(
        summary: DiagnosisSummaryDto,
        totalDurationMs: Long = DEFAULT_TOTAL_DURATION_MS,
        hasUserPcm: Boolean = true,
        hasSongAudio: Boolean = summary.songId != null,
    ) {
        this.totalDurationMs = totalDurationMs.coerceAtLeast(1L)
        this.takeStartMediaFrame = summary.takeStartMediaFrame.coerceAtLeast(0L)
        waveformHolder.totalDurationMs.longValue = this.totalDurationMs
        val defaultTab = if (mode == SingMode.SOLO) DiagnosisTab.SCORE else DiagnosisTab.COMPARE
        val savedTab = savedStateHandle.get<String>(KEY_SELECTED_TAB)
            ?.let { runCatching { DiagnosisTab.valueOf(it) }.getOrNull() }
            ?: defaultTab
        val savedPreset = savedStateHandle.get<String>(KEY_MIX_PRESET)
            ?.let { runCatching { CompareMixPreset.valueOf(it) }.getOrNull() }
            ?: CompareMixPreset.BALANCED
        val savedLrSplit = savedStateHandle.get<Boolean>(KEY_LR_SPLIT) ?: false
        val savedExpanded = savedStateHandle.get<ArrayList<String>>(KEY_EXPANDED_SECTIONS)
            ?.mapNotNull { runCatching { FindingCategory.valueOf(it) }.getOrNull() }
            ?.toSet()
            ?: setOf(FindingCategory.PRIORITY)

        _uiState.value = DiagnosisUiState.Ready(
            summary = summary,
            tier0Warnings = summary.tier0Warnings,
            selectedTab = savedTab,
            mixPreset = savedPreset,
            lrSplit = savedLrSplit,
            isPlaying = false,
            expandedSections = savedExpanded,
            activeDetailFinding = null,
            hasUserPcm = hasUserPcm,
            hasSongAudio = hasSongAudio,
        )
    }

    fun runAnalysisAndRenderWaveform(
        userFeatures: ExtractedFeaturesDto,
        refFeatures: ExtractedFeaturesDto? = null,
        rmsDbfs100fps: FloatArray = FloatArray(0),
        barColorArgb: Int,
        bgColorArgb: Int,
        waveformWidth: Int = 1024,
        waveformHeight: Int = 128,
        refRmsDbfs: Float = Float.NaN,
        userRmsDbfs: Float = Float.NaN,
    ) {
        this.refRmsDbfs = refRmsDbfs
        this.userRmsDbfs = userRmsDbfs
        loadPersistedSummaryJob?.cancel()
        loadPersistedSummaryJob = null
        analysisJob?.cancel()
        analysisJob = viewModelScope.launch {
            val (result, bitmap) = withContext(Dispatchers.Default) {
                val analysis = analysisPipeline.analyze(
                    userFeatures = userFeatures,
                    refFeatures = refFeatures,
                    rmsDbfs100fps = rmsDbfs100fps,
                    waveformWidth = waveformWidth,
                )
                val rendered = generateWaveformImageBitmap(
                    peaks = analysis.waveformPeaks,
                    width = waveformWidth,
                    height = waveformHeight,
                    barColorArgb = barColorArgb,
                    bgColorArgb = bgColorArgb,
                )
                analysis to rendered
            }
            val durationMs = (userFeatures.totalSamples / FRAMES_PER_MS).coerceAtLeast(1L)
            withContext(Dispatchers.Main.immediate) {
                waveformHolder.waveformBitmap.value = bitmap
                setReadySummary(
                    summary = result.summary,
                    totalDurationMs = durationMs,
                    hasUserPcm = true,
                    hasSongAudio = result.summary.songId != null || refFeatures != null,
                )
            }
        }
    }

    fun onEvent(event: DiagnosisUiEvent) {
        when (event) {
            is DiagnosisUiEvent.SelectTab -> {
                savedStateHandle[KEY_SELECTED_TAB] = event.tab.name
                updateReady { it.copy(selectedTab = event.tab) }
            }

            is DiagnosisUiEvent.SelectMixPreset -> {
                val ready = _uiState.value as? DiagnosisUiState.Ready ?: return
                savedStateHandle[KEY_MIX_PRESET] = event.preset.name
                updateReady { it.copy(mixPreset = event.preset) }
                applyCompareMix(event.preset, ready.lrSplit)
            }

            DiagnosisUiEvent.ToggleLrSplit -> {
                val ready = _uiState.value as? DiagnosisUiState.Ready ?: return
                val nextSplit = !ready.lrSplit
                savedStateHandle[KEY_LR_SPLIT] = nextSplit
                updateReady { it.copy(lrSplit = nextSplit) }
                applyCompareMix(ready.mixPreset, nextSplit)
            }

            DiagnosisUiEvent.TogglePlayPause -> {
                val ready = _uiState.value as? DiagnosisUiState.Ready ?: return
                val nextPlaying = !ready.isPlaying
                if (nextPlaying) {
                    if (!ready.hasUserPcm) {
                        _effects.trySend(UiEffect.ShowSnackbar("音声データが退避済みのため再生できません"))
                        return
                    }
                    val playheadMs = waveformHolder.playheadMs.longValue.coerceIn(0L, totalDurationMs)
                    val startFrame = takeStartMediaFrame + playheadMs * FRAMES_PER_MS
                    startComparePlayback(
                        startFrame = startFrame,
                        loopRange = null,
                        mixPreset = ready.mixPreset,
                        lrSplit = ready.lrSplit,
                        isAbLoop = false,
                    )
                } else {
                    stopPlaybackIfActive()
                    updateReady { it.copy(isPlaying = false) }
                }
            }

            is DiagnosisUiEvent.SeekTo -> {
                val clampedMs = event.ms.coerceIn(0L, totalDurationMs)
                waveformHolder.playheadMs.longValue = clampedMs
                val currentlyPlaying = (_uiState.value as? DiagnosisUiState.Ready)?.isPlaying == true
                if (!currentlyPlaying) return
                val frame = takeStartMediaFrame + clampedMs * FRAMES_PER_MS
                viewModelScope.launch(controlDispatcher) {
                    val handle = engineHandle
                    if (handle != 0L) {
                        val status = gateway.seekMediaFrame(handle, frame)
                        if (status != MwStatus.OK) {
                            withContext(Dispatchers.Main.immediate) {
                                emitError(status)
                            }
                        }
                    }
                }
            }

            is DiagnosisUiEvent.ToggleSection -> {
                val ready = _uiState.value as? DiagnosisUiState.Ready ?: return
                val nextExpanded = if (event.category in ready.expandedSections) {
                    ready.expandedSections - event.category
                } else {
                    ready.expandedSections + event.category
                }
                savedStateHandle[KEY_EXPANDED_SECTIONS] = ArrayList(nextExpanded.map { it.name })
                updateReady { it.copy(expandedSections = nextExpanded) }
            }

            is DiagnosisUiEvent.OpenFindingDetail -> {
                updateReady { it.copy(activeDetailFinding = event.finding) }
            }

            DiagnosisUiEvent.DismissFindingDetail -> {
                // DD-6 §2 / §5: explicitly stop A/B loop playback when CorrectionDetailSheet is dismissed.
                stopPlaybackIfActive()
                updateReady { it.copy(activeDetailFinding = null, isPlaying = false) }
            }

            is DiagnosisUiEvent.SelectTimbreChoice -> {
                logger.info(TAG, "Timbre choice selected for ${event.ruleId}: keepAsTrait=${event.keepAsTrait}")
            }

            DiagnosisUiEvent.ToggleAbLoopPlayback -> {
                val ready = _uiState.value as? DiagnosisUiState.Ready ?: return
                val finding = ready.activeDetailFinding
                if (isAbLoopPlaying || finding == null) {
                    stopPlaybackIfActive()
                    updateReady { it.copy(isPlaying = false) }
                } else {
                    if (!ready.hasUserPcm) {
                        _effects.trySend(UiEffect.ShowSnackbar("音声データが退避済みのため再生できません"))
                        return
                    }
                    val loopRange = AbLoopClamp.clampFindingLoop(
                        startMs = finding.startMs,
                        endMs = finding.endMs,
                        isSongWide = finding.isSongWide,
                        totalDurationMs = totalDurationMs,
                    )
                    val startFrame = takeStartMediaFrame + (loopRange?.first ?: 0L) * FRAMES_PER_MS
                    startComparePlayback(
                        startFrame = startFrame,
                        loopRange = loopRange,
                        mixPreset = ready.mixPreset,
                        lrSplit = ready.lrSplit,
                        isAbLoop = true,
                    )
                }
            }

            is DiagnosisUiEvent.RetryWithFocus -> {
                stopPlaybackIfActive()
                releaseLeaseSynchronously()
                val finding: FindingDto? = event.finding
                val clamped = if (finding != null) {
                    AbLoopClamp.clampFindingLoop(
                        startMs = finding.startMs,
                        endMs = finding.endMs,
                        isSongWide = finding.isSongWide,
                        totalDurationMs = totalDurationMs,
                    )
                } else {
                    null
                }
                val octaveShift = (savedStateHandle.get<Int>(KEY_OCTAVE_SHIFT) ?: 0).coerceIn(-2, 2)
                _effects.trySend(
                    UiEffect.NavigateTo(
                        SingRoute(
                            mode = mode,
                            songId = if (mode == SingMode.KARAOKE) songId else null,
                            focusRuleId = finding?.ruleId,
                            loopStartMs = clamped?.first,
                            loopEndMs = clamped?.second,
                            octaveShift = octaveShift,
                        ),
                    ),
                )
            }

            DiagnosisUiEvent.ClickRerecord -> {
                stopPlaybackIfActive()
                releaseLeaseSynchronously()
                val octaveShift = (savedStateHandle.get<Int>(KEY_OCTAVE_SHIFT) ?: 0).coerceIn(-2, 2)
                _effects.trySend(
                    UiEffect.NavigateTo(
                        SingRoute(
                            mode = mode,
                            songId = if (mode == SingMode.KARAOKE) songId else null,
                            octaveShift = octaveShift,
                        ),
                    ),
                )
            }

            DiagnosisUiEvent.ClickOpenCalibration -> {
                logger.info(TAG, "Open calibration requested from Diagnosis")
            }

            DiagnosisUiEvent.CancelRegeneration -> {
                logger.info(TAG, "Cancel ref_features regeneration requested")
                _effects.trySend(UiEffect.NavigateBack)
            }

            DiagnosisUiEvent.ClickBack -> {
                stopPlaybackIfActive()
                releaseLeaseSynchronously()
                _effects.trySend(UiEffect.NavigateBack)
            }
        }
    }

    private fun startComparePlayback(
        startFrame: Long,
        loopRange: Pair<Long, Long>?,
        mixPreset: CompareMixPreset,
        lrSplit: Boolean,
        isAbLoop: Boolean,
    ) {
        val focusGranted = audioFocusRequester?.invoke(false) ?: true
        if (!focusGranted) {
            _effects.trySend(UiEffect.ShowSnackbar("他のアプリが音声を使用中のため再生できません"))
            if (isAbLoop) {
                isAbLoopPlaying = false
                waveformHolder.loopRangeMs.value = null
            }
            updateReady { it.copy(isPlaying = false) }
            return
        }
        lastEmittedErrorCode = 0
        val myGen = playbackGeneration.incrementAndGet()
        controlJob?.cancel()
        controlJob = viewModelScope.launch(controlDispatcher) {
            var audioAcquired = false
            var started = false
            var uiCommitted = false
            try {
                val coord = exclusivityCoordinator
                if (coord != null) {
                    val res = coord.requestStartAudio()
                    if (res is AudioStartResult.BusyPausing) {
                        withContext(Dispatchers.Main.immediate) {
                            _effects.trySend(
                                UiEffect.ShowSnackbar("音源分離を停止中のため再生を開始できません"),
                            )
                            if (isAbLoop) {
                                isAbLoopPlaying = false
                                waveformHolder.loopRangeMs.value = null
                            }
                            updateReady { it.copy(isPlaying = false) }
                        }
                        return@launch
                    }
                    audioAcquired = true
                }
                started = startComparePlaybackOnControlLane(startFrame, mixPreset, lrSplit)
                if (started && isAbLoop) {
                    val handle = engineHandle
                    if (handle != 0L) {
                        gateway.seekMediaFrame(handle, startFrame)
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (started) {
                        uiCommitted = true
                        if (isAbLoop) {
                            isAbLoopPlaying = true
                            waveformHolder.loopRangeMs.value = loopRange
                        }
                        if (isUiStarted) {
                            startEventPolling()
                        }
                        updateReady { it.copy(isPlaying = true) }
                    } else {
                        if (isAbLoop) {
                            isAbLoopPlaying = false
                            waveformHolder.loopRangeMs.value = null
                        }
                        updateReady { it.copy(isPlaying = false) }
                    }
                }
            } finally {
                if (!uiCommitted) {
                    if (started && engineHandle != 0L && !isCleared.get()) {
                        val handle = engineHandle
                        if (handle != 0L) {
                            withContext(NonCancellable + controlDispatcher) {
                                gateway.stopAndFinalize(handle, LongArray(4), FloatArray(6))
                            }
                        }
                    }
                    if (playbackGeneration.get() == myGen) {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            audioFocusAbandoner?.invoke()
                        }
                        if (audioAcquired) {
                            withContext(NonCancellable) {
                                exclusivityCoordinator?.onAudioStopped()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun stopPlaybackIfActive() {
        playbackGeneration.incrementAndGet()
        controlJob?.cancel()
        controlJob = null
        stopEventPolling()
        isAbLoopPlaying = false
        waveformHolder.loopRangeMs.value = null
        audioFocusAbandoner?.invoke()
        val handle = engineHandle
        val scope = cleanupScope
        if (handle != 0L) {
            if (scope != null) {
                scope.launch(NonCancellable + controlDispatcher) {
                    gateway.stopAndFinalize(handle, LongArray(4), FloatArray(6))
                    exclusivityCoordinator?.onAudioStopped()
                }
            } else {
                gateway.stopAndFinalize(handle, LongArray(4), FloatArray(6))
                exclusivityCoordinator?.let { coord ->
                    viewModelScope.launch(NonCancellable) { coord.onAudioStopped() }
                }
            }
        } else {
            exclusivityCoordinator?.let { coord ->
                (scope ?: viewModelScope).launch(NonCancellable) { coord.onAudioStopped() }
            }
        }
    }

    private suspend fun startComparePlaybackOnControlLane(
        startFrame: Long,
        mixPreset: CompareMixPreset,
        lrSplit: Boolean,
    ): Boolean {
        if (isCleared.get()) return false
        if (engineHandle == 0L) {
            val created = gateway.create(SAMPLE_RATE_HZ)
            if (isCleared.get()) {
                if (created != 0L) gateway.destroy(created)
                return false
            }
            engineHandle = created
        }
        val handle = engineHandle
        if (handle == 0L) {
            withContext(Dispatchers.Main.immediate) { emitError(MwStatus.ERR_AUDIO_OPEN_FAILED) }
            return false
        }
        val resolvedPaths = runCatching {
            val safeTakeId = MiswolfStorageLayout.requireSafeSegment(takeId, "takeId")
            val layout = storageLayout
            if (mode == SingMode.KARAOKE) {
                val safeSongId = MiswolfStorageLayout.requireSafeSegment(songId.orEmpty(), "songId")
                if (layout != null) {
                    Triple(
                        layout.songInstFile(safeSongId).path,
                        layout.songRefVocalFile(safeSongId).path,
                        layout.takeUserPcmFile(safeSongId, safeTakeId).path,
                    )
                } else {
                    Triple(
                        "song_${safeSongId}_inst.pcm",
                        "song_${safeSongId}_vocal.pcm",
                        "take_$safeTakeId.pcm",
                    )
                }
            } else {
                val userPath = layout?.soloTakeUserPcmFile(safeTakeId)?.path ?: "take_$safeTakeId.pcm"
                Triple("", "", userPath)
            }
        }.getOrNull()
        if (resolvedPaths == null) {
            withContext(Dispatchers.Main.immediate) { emitError(MwStatus.ERR_INVALID_ARG) }
            return false
        }
        val status = gateway.startCompare(
            handle = handle,
            instPcmPath = resolvedPaths.first,
            refVocalPcmPath = resolvedPaths.second,
            userPcmPath = resolvedPaths.third,
            startMediaFrame = startFrame,
            userFrameOffset = takeStartMediaFrame,
        )
        if (status != MwStatus.OK) {
            withContext(Dispatchers.Main.immediate) { emitError(status) }
            return false
        }
        applyCompareMixOnControlLane(handle, mixPreset, lrSplit)
        return true
    }

    private fun applyCompareMix(preset: CompareMixPreset, lrSplit: Boolean) {
        viewModelScope.launch(controlDispatcher) {
            val handle = engineHandle
            if (handle == 0L) return@launch
            applyCompareMixOnControlLane(handle, preset, lrSplit)
        }
    }

    private suspend fun applyCompareMixOnControlLane(
        handle: Long,
        preset: CompareMixPreset,
        lrSplit: Boolean,
    ) {
        val gains = CompareMixCalculator.computeMix(
            preset = preset,
            lrSplit = lrSplit,
            refRmsDbfs = refRmsDbfs,
            userRmsDbfs = userRmsDbfs,
        )
        val status = gateway.setCompareMix(
            handle = handle,
            refWeight = gains.refWeight,
            userWeight = gains.userWeight,
            instWeight = gains.instWeight,
            lrSplit = gains.lrSplit,
        )
        if (status != MwStatus.OK) {
            withContext(Dispatchers.Main.immediate) { emitError(status) }
        }
    }

    private fun startEventPolling() {
        stopEventPolling()
        eventPollJob = viewModelScope.launch {
            while (isActive) {
                if (engineHandle != 0L) {
                    val rc = gateway.pollEngineEvent(engineHandle, pollEventBuffer)
                    when {
                        rc == 1 -> {
                            val ev = pollEventBuffer[0]
                            pollEventBuffer[0] = 0
                            if (ev == MwStatus.OK) {
                                isAbLoopPlaying = false
                                waveformHolder.loopRangeMs.value = null
                                updateReady { it.copy(isPlaying = false) }
                                break
                            } else if (ev != lastEmittedErrorCode) {
                                lastEmittedErrorCode = ev
                                emitError(ev)
                            }
                        }
                        rc < 0 -> {
                            if (rc != lastEmittedErrorCode) {
                                lastEmittedErrorCode = rc
                                emitError(rc)
                            }
                        }
                    }
                }
                delay(EVENT_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopEventPolling() {
        eventPollJob?.cancel()
        eventPollJob = null
    }

    private fun emitError(statusCode: Int) {
        val hint = resolver.recoveryHintForStatus(statusCode)
        logger.warn(TAG, "Diagnosis error $statusCode: $hint")
        _effects.trySend(UiEffect.ShowSnackbar(hint))
    }

    private inline fun updateReady(transform: (DiagnosisUiState.Ready) -> DiagnosisUiState.Ready) {
        _uiState.update { current ->
            if (current is DiagnosisUiState.Ready) transform(current) else current
        }
    }

    private fun acquireLease() {
        val newLease = leaseRegistry.acquire(songId = songId, takeId = takeId)
        activeLease.getAndSet(newLease)?.close()
    }

    private fun releaseLeaseSynchronously() {
        activeLease.getAndSet(null)?.close()
    }

    private fun readSavedMode(): SingMode {
        val raw = savedStateHandle.get<String>(KEY_MODE) ?: return SingMode.SOLO
        return runCatching { SingMode.valueOf(raw) }.getOrDefault(SingMode.SOLO)
    }

    override fun onCleared() {
        isCleared.set(true)
        playbackGeneration.incrementAndGet()
        controlJob?.cancel()
        controlJob = null
        loadPersistedSummaryJob?.cancel()
        loadPersistedSummaryJob = null
        analysisJob?.cancel()
        analysisJob = null
        stopEventPolling()
        isAbLoopPlaying = false
        waveformHolder.clear()
        audioFocusAbandoner?.invoke()
        val handleToDestroy: Long
        val deferred: Boolean
        synchronized(handleLifecycleLock) {
            handleToDestroy = engineHandle
            engineHandle = 0L
            if (analysisInFlight && handleToDestroy != 0L) {
                deferredDestroyHandle = handleToDestroy
                deferred = true
            } else {
                deferred = false
            }
        }
        if (!deferred) {
            if (handleToDestroy != 0L) {
                destroyHandleAndReleaseLease(handleToDestroy)
            } else {
                releaseLeaseSynchronously()
                exclusivityCoordinator?.let { coord ->
                    (cleanupScope ?: viewModelScope).launch(NonCancellable) { coord.onAudioStopped() }
                }
            }
        }
        super.onCleared()
    }

    private fun destroyHandleAndReleaseLease(handleToDestroy: Long) {
        val scope = cleanupScope
        val coord = exclusivityCoordinator
        if (scope != null) {
            scope.launch(NonCancellable + controlDispatcher) {
                gateway.stopAndFinalize(handleToDestroy, LongArray(4), FloatArray(6))
                gateway.destroy(handleToDestroy)
                releaseLeaseSynchronously()
                coord?.onAudioStopped()
            }
        } else {
            gateway.stopAndFinalize(handleToDestroy, LongArray(4), FloatArray(6))
            gateway.destroy(handleToDestroy)
            releaseLeaseSynchronously()
            coord?.let { c -> viewModelScope.launch(NonCancellable) { c.onAudioStopped() } }
        }
    }

    companion object {
        private const val TAG = "DiagnosisViewModel"
        const val KEY_TAKE_ID = "takeId"
        const val KEY_MODE = "mode"
        const val KEY_SONG_ID = "songId"
        const val KEY_SELECTED_TAB = "selectedTab"
        const val KEY_MIX_PRESET = "mixPreset"
        const val KEY_LR_SPLIT = "lrSplit"
        const val KEY_EXPANDED_SECTIONS = "expandedSections"
        const val KEY_OCTAVE_SHIFT = "octaveShift"

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                val container = MiswolfApplication.containerFrom(appContext)
                return DiagnosisViewModel(
                    savedStateHandle = extras.createSavedStateHandle(),
                    gateway = container.audioGateway,
                    leaseRegistry = container.leaseRegistry,
                    storageLayout = container.storageLayout,
                    takeSummaryRepository = container.takeSummaryRepository,
                    takeAnalysisUseCase = container.takeAnalysisUseCase,
                    controlDispatcher = container.audioControlDispatcher,
                    cleanupScope = container.appScope,
                    exclusivityCoordinator = container.exclusivityCoordinator,
                ) as T
            }
        }
    }
}

// -----------------------------------------------------------------------------
// CalibrationViewModel
// -----------------------------------------------------------------------------

class CalibrationViewModel(
    private val gateway: AudioEngineGateway = NativeAudioEngineGateway(),
    private val logger: DiagnosticRingLogger = DiagnosticRingLogger.shared,
    private val controlDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val cleanupScope: CoroutineScope? = null,
    private val calibrationStore: CalibrationProfileStore? = null,
    private val routeSnapshotProvider: () -> AudioRouteSnapshot? = { null },
) : ViewModel() {
    constructor() : this(
        gateway = NativeAudioEngineGateway(),
        logger = DiagnosticRingLogger.shared,
        controlDispatcher = Dispatchers.Main.immediate,
        cleanupScope = null,
        calibrationStore = null,
        routeSnapshotProvider = { null },
    )

    private val resolver = MessageKeyResolver(logger)
    @Volatile
    private var engineHandle: Long = 0L
    private val isCleared = AtomicBoolean(false)
    private var calibrationJob: Job? = null

    private val _uiState = MutableStateFlow(CalibrationUiState())
    val uiState: StateFlow<CalibrationUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()
    private val userModified = AtomicBoolean(false)
    private var restoreJob: Job? = null

    init {
        val store = calibrationStore
        if (store != null) {
            restoreJob = viewModelScope.launch(Dispatchers.IO) {
                val snap = routeSnapshotProvider() ?: return@launch
                val saved = runCatching { store.load(snap.compositeRouteKey()) }.getOrNull() ?: return@launch
                if (userModified.get()) return@launch
                _uiState.update { current ->
                    if (userModified.get()) {
                        current
                    } else {
                        current.copy(
                            noiseFloorDbfs = saved.noiseFloorDbfs,
                            floorClampRatio = saved.floorClampRatio,
                            latencyOffsetSamples = saved.latencyOffsetSamples(SAMPLE_RATE_HZ),
                            chestBaseline = saved.chestBaseline,
                            falsettoBaseline = saved.falsettoBaseline,
                        )
                    }
                }
            }
        }
    }

    fun onEvent(event: CalibrationUiEvent) {
        when (event) {
            is CalibrationUiEvent.SelectPhase -> {
                if (_uiState.value.phaseStatus is CalibrationPhaseStatus.Running) return
                _uiState.update {
                    it.copy(
                        currentPhase = event.phase,
                        phaseStatus = CalibrationPhaseStatus.Idle,
                    )
                }
            }

            CalibrationUiEvent.NextPhase -> {
                if (_uiState.value.phaseStatus is CalibrationPhaseStatus.Running) return
                val next = nextPhaseAfter(_uiState.value.currentPhase) ?: return
                _uiState.update {
                    it.copy(
                        currentPhase = next,
                        phaseStatus = CalibrationPhaseStatus.Idle,
                    )
                }
            }

            is CalibrationUiEvent.StartPhase -> runPhase(event.phase)

            CalibrationUiEvent.SkipOptionalPhase -> {
                if (_uiState.value.phaseStatus is CalibrationPhaseStatus.Running) return
                val current = _uiState.value.currentPhase
                when (current) {
                    CalibrationPhase.LATENCY_LOOPBACK -> {
                        _uiState.update {
                            it.copy(
                                currentPhase = CalibrationPhase.CHEST_BASELINE,
                                phaseStatus = CalibrationPhaseStatus.Skipped,
                            )
                        }
                    }

                    CalibrationPhase.CHEST_BASELINE -> {
                        _uiState.update {
                            it.copy(
                                currentPhase = CalibrationPhase.FALSETTO_BASELINE,
                                phaseStatus = CalibrationPhaseStatus.Skipped,
                            )
                        }
                    }

                    CalibrationPhase.FALSETTO_BASELINE -> {
                        _uiState.update {
                            it.copy(phaseStatus = CalibrationPhaseStatus.Skipped)
                        }
                    }

                    CalibrationPhase.SILENCE_NOISE_FLOOR -> Unit
                }
            }

            is CalibrationUiEvent.UpdateManualLatency -> {
                userModified.set(true)
                restoreJob?.cancel()
                val clamped = event.offsetSamples.coerceIn(MIN_LATENCY_OFFSET_SAMPLES, MAX_LATENCY_OFFSET_SAMPLES)
                _uiState.update { it.copy(latencyOffsetSamples = clamped) }
            }

            CalibrationUiEvent.ApplyAndClose -> applyCalibration()

            CalibrationUiEvent.Dismiss -> {
                _effects.trySend(UiEffect.NavigateBack)
            }
        }
    }

    private fun nextPhaseAfter(phase: CalibrationPhase): CalibrationPhase? = when (phase) {
        CalibrationPhase.SILENCE_NOISE_FLOOR -> CalibrationPhase.LATENCY_LOOPBACK
        CalibrationPhase.LATENCY_LOOPBACK -> CalibrationPhase.CHEST_BASELINE
        CalibrationPhase.CHEST_BASELINE -> CalibrationPhase.FALSETTO_BASELINE
        CalibrationPhase.FALSETTO_BASELINE -> null
    }

    private fun parseVoiceBaseline(phase: CalibrationPhase, metrics: FloatArray): VoiceBaselineDto? {
        if (metrics.size < 11) return null
        // DD-1 §4.3 / CalibrationMetrics::to_array exact layout:
        // [3]=f0_median_midi, [4]=hnr_median_db, [5]=cpp_median_db, [6]=h1_h2_median_db,
        // [7]=rms_median_dbfs, [8]=f0_p10_midi, [9]=f0_p90_midi, [10]=voiced_duration_ms
        val f0Med = metrics[3]
        val hnr = metrics[4]
        val cpp = metrics[5]
        val h1h2 = metrics[6]
        val rms = metrics[7]
        val f0P10 = metrics[8]
        val f0P90 = metrics[9]
        val voicedMsF = metrics[10]
        val allFinite = f0Med.isFinite() && f0P10.isFinite() && f0P90.isFinite() &&
            hnr.isFinite() && cpp.isFinite() && rms.isFinite() && voicedMsF.isFinite()
        val voicedMs = if (voicedMsF.isFinite()) voicedMsF.toLong() else 0L
        if (!allFinite || voicedMs < MIN_BASELINE_VOICED_MS) return null
        return VoiceBaselineDto(
            f0MedianMidi = f0Med,
            f0P10Midi = f0P10,
            f0P90Midi = f0P90,
            hnrMedianDb = hnr,
            cppMedianDb = cpp,
            h1H2MedianDb = if (phase == CalibrationPhase.CHEST_BASELINE && h1h2.isFinite()) h1h2 else null,
            rmsMedianDbfs = rms,
            voicedDurationMs = voicedMs,
        )
    }

    private fun runPhase(phase: CalibrationPhase) {
        userModified.set(true)
        restoreJob?.cancel()
        calibrationJob?.cancel()
        _uiState.update {
            it.copy(
                currentPhase = phase,
                phaseStatus = CalibrationPhaseStatus.Running,
            )
        }
        calibrationJob = viewModelScope.launch {
            val (status, localMetrics) = withContext(controlDispatcher) {
                val metrics = FloatArray(11)
                if (isCleared.get()) return@withContext MwStatus.ERR_CANCELLED to metrics
                if (engineHandle == 0L) {
                    val created = gateway.create(SAMPLE_RATE_HZ)
                    if (isCleared.get()) {
                        if (created != 0L) gateway.destroy(created)
                        return@withContext MwStatus.ERR_CANCELLED to metrics
                    }
                    engineHandle = created
                }
                val code = if (engineHandle != 0L) {
                    gateway.runCalibrationPhase(engineHandle, phase.ordinal + 1, metrics)
                } else {
                    MwStatus.ERR_AUDIO_OPEN_FAILED
                }
                code to metrics
            }

            when (status) {
                MwStatus.OK -> {
                    _uiState.update { current ->
                        when (phase) {
                            CalibrationPhase.SILENCE_NOISE_FLOOR -> current.copy(
                                phaseStatus = CalibrationPhaseStatus.Succeeded,
                                noiseFloorDbfs = localMetrics[0],
                                floorClampRatio = localMetrics[1],
                            )

                            CalibrationPhase.LATENCY_LOOPBACK -> {
                                val rawLatency = localMetrics[2]
                                val nextLatency = if (rawLatency.isFinite()) {
                                    rawLatency.toLong()
                                        .coerceIn(MIN_LATENCY_OFFSET_SAMPLES, MAX_LATENCY_OFFSET_SAMPLES)
                                } else {
                                    current.latencyOffsetSamples
                                }
                                current.copy(
                                    phaseStatus = CalibrationPhaseStatus.Succeeded,
                                    latencyOffsetSamples = nextLatency,
                                )
                            }

                            CalibrationPhase.CHEST_BASELINE -> {
                                val baseline = parseVoiceBaseline(phase, localMetrics)
                                if (baseline != null) {
                                    current.copy(
                                        phaseStatus = CalibrationPhaseStatus.Succeeded,
                                        chestBaseline = baseline,
                                    )
                                } else {
                                    current.copy(phaseStatus = CalibrationPhaseStatus.LowSnrFallback)
                                }
                            }

                            CalibrationPhase.FALSETTO_BASELINE -> {
                                val baseline = parseVoiceBaseline(phase, localMetrics)
                                if (baseline != null) {
                                    current.copy(
                                        phaseStatus = CalibrationPhaseStatus.Succeeded,
                                        falsettoBaseline = baseline,
                                    )
                                } else {
                                    current.copy(phaseStatus = CalibrationPhaseStatus.LowSnrFallback)
                                }
                            }
                        }
                    }
                }

                MwStatus.ERR_CALIBRATION_LOW_SNR -> {
                    val hint = when (phase) {
                        CalibrationPhase.CHEST_BASELINE,
                        CalibrationPhase.FALSETTO_BASELINE,
                        -> "有声区間が短いため基準値を計測できませんでした。もう少し大きく長く発声して再計測してください。"
                        else -> resolver.recoveryHintForStatus(status)
                    }
                    logger.warn(TAG, "Calibration phase $phase low SNR: $hint")
                    _uiState.update { it.copy(phaseStatus = CalibrationPhaseStatus.LowSnrFallback) }
                    _effects.trySend(UiEffect.ShowSnackbar(hint))
                }

                else -> {
                    val hint = resolver.recoveryHintForStatus(status)
                    logger.warn(TAG, "Calibration phase $phase failed ($status): $hint")
                    _uiState.update { it.copy(phaseStatus = CalibrationPhaseStatus.Error(status)) }
                    _effects.trySend(UiEffect.ShowSnackbar(hint))
                }
            }
        }
    }

    private fun applyCalibration() {
        val state = _uiState.value
        viewModelScope.launch {
            val status = withContext(controlDispatcher) {
                if (isCleared.get()) return@withContext MwStatus.ERR_CANCELLED
                if (engineHandle == 0L) {
                    val created = gateway.create(SAMPLE_RATE_HZ)
                    if (isCleared.get()) {
                        if (created != 0L) gateway.destroy(created)
                        return@withContext MwStatus.ERR_CANCELLED
                    }
                    engineHandle = created
                }
                if (engineHandle != 0L) {
                    gateway.applyCalibration(
                        handle = engineHandle,
                        noiseFloorDbfs = state.noiseFloorDbfs,
                        latencyOffsetSamples = state.latencyOffsetSamples,
                    )
                } else {
                    MwStatus.ERR_AUDIO_OPEN_FAILED
                }
            }
            if (status != MwStatus.OK) {
                val hint = resolver.recoveryHintForStatus(status)
                logger.warn(TAG, "applyCalibration failed ($status): $hint")
                _effects.trySend(UiEffect.ShowSnackbar(hint))
                return@launch
            }
            val store = calibrationStore
            val savedOk = if (store != null) {
                withContext(Dispatchers.IO) {
                    val snap = routeSnapshotProvider()
                    val inputType = snap?.inputDeviceType ?: 0
                    val outputType = snap?.outputDeviceType ?: 0
                    val sr = snap?.sampleRateHz ?: SAMPLE_RATE_HZ
                    val profile = CalibrationProfile(
                        routeKey = CalibrationProfile.compositeKey(inputType, outputType, sr),
                        inputDeviceType = inputType,
                        outputDeviceType = outputType,
                        sampleRateHz = sr,
                        noiseFloorDbfs = state.noiseFloorDbfs,
                        latencyOffsetMs = CalibrationProfile.samplesToClampedMs(state.latencyOffsetSamples, SAMPLE_RATE_HZ),
                        floorClampRatio = state.floorClampRatio,
                        updatedAtUtcMs = System.currentTimeMillis(),
                        chestBaseline = state.chestBaseline,
                        falsettoBaseline = state.falsettoBaseline,
                    )
                    runCatching { store.save(profile) }.onFailure { err ->
                        logger.warn(TAG, "Failed to persist calibration profile: ${err.message}")
                    }.isSuccess
                }
            } else {
                true
            }
            if (!savedOk) {
                _effects.trySend(
                    UiEffect.ShowSnackbar("キャリブレーション結果の保存に失敗しました。ストレージ容量を確認して再度お試しください。"),
                )
                return@launch
            }
            _effects.trySend(UiEffect.NavigateBack)
        }
    }

    override fun onCleared() {
        isCleared.set(true)
        calibrationJob?.cancel()
        calibrationJob = null
        val handleToDestroy = engineHandle
        engineHandle = 0L
        if (handleToDestroy != 0L) {
            val scope = cleanupScope
            if (scope != null) {
                scope.launch(NonCancellable + controlDispatcher) {
                    gateway.destroy(handleToDestroy)
                }
            } else {
                gateway.destroy(handleToDestroy)
            }
        }
        super.onCleared()
    }

    companion object {
        private const val TAG = "CalibrationViewModel"
        private const val MIN_BASELINE_VOICED_MS = 500L

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val container = MiswolfApplication.containerFrom(appContext)
                val safeContext = appContext.applicationContext
                return CalibrationViewModel(
                    gateway = container.audioGateway,
                    controlDispatcher = container.audioControlDispatcher,
                    cleanupScope = container.appScope,
                    calibrationStore = container.calibrationProfileStore,
                    routeSnapshotProvider = {
                        AudioSessionSystemObserver.queryCurrentRouteSnapshot(safeContext)
                    },
                ) as T
            }
        }
    }
}

// -----------------------------------------------------------------------------
// KaraokeViewModel
// -----------------------------------------------------------------------------

class KaraokeViewModel(
    private val controller: KaraokeStateController,
    private val appContext: Context? = null,
    private val storageLayout: MiswolfStorageLayout? = null,
    private val modelImportManager: ModelImportManager? = null,
) : ViewModel() {
    val uiState: StateFlow<KaraokeUiState> = controller.uiState
    val effects: Flow<UiEffect> = controller.effects

    private data class PendingSeparationRequest(
        val uriString: String,
        val title: String,
        val model: InstalledModelInfo,
    )

    @Volatile
    private var boundService: SeparationForegroundService? = null
    private var serviceBound: Boolean = false
    private var serviceObserverJob: Job? = null
    private var pendingSeparation: PendingSeparationRequest? = null
    private var refreshJob: Job? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val localBinder = service as? SeparationForegroundService.LocalBinder ?: return
            val fgs = localBinder.getService()
            boundService = fgs
            observeService(fgs)
            val pending = pendingSeparation
            if (pending != null) {
                pendingSeparation = null
                fgs.startSeparationJob(
                    uriString = pending.uriString,
                    title = pending.title,
                    model = pending.model,
                )
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            serviceObserverJob?.cancel()
            serviceObserverJob = null
            controller.updateSeparationBanner(null)
        }

        override fun onBindingDied(name: ComponentName?) {
            boundService = null
            serviceBound = false
            serviceObserverJob?.cancel()
            serviceObserverJob = null
            pendingSeparation = null
            controller.updateSeparationBanner(null)
        }
    }

    init {
        refreshLibrary()
    }

    fun refreshLibrary() {
        val layout = storageLayout
        val importer = modelImportManager
        if (layout == null && importer == null) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            val models = importer?.listInstalledModels().orEmpty().map { info ->
                InstalledModelSummary(
                    modelId = info.manifest.modelId,
                    sourceType = info.manifest.sourceType,
                )
            }
            val songs = if (layout != null) scanInstalledSongs(layout) else emptyList()
            withContext(Dispatchers.Main.immediate) {
                controller.updateInstalledModels(models)
                controller.updateSongs(songs)
            }
        }
    }

    fun updateSongs(songs: List<SongListItem>) {
        controller.updateSongs(songs)
    }

    fun updateSeparationBanner(banner: SeparationBannerState?) {
        controller.updateSeparationBanner(banner)
    }

    internal fun requestStartSeparation(uriString: String, title: String) {
        val ctx = appContext ?: return
        val importer = modelImportManager ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val model = importer.listInstalledModels().firstOrNull()
            if (model == null) {
                withContext(Dispatchers.Main.immediate) {
                    controller.showImportError("分離モデルが未導入です。先にモデル（JSON + ONNX）を導入してください。")
                }
                return@launch
            }
            withContext(Dispatchers.Main.immediate) {
                val startIntent = SeparationForegroundService.createStartIntent(ctx)
                runCatching {
                    ContextCompat.startForegroundService(ctx, startIntent)
                }.onFailure { e ->
                    DiagnosticRingLogger.shared.warn(TAG, "Failed to start SeparationForegroundService: ${e.message}")
                    controller.showMessage("音源分離サービスを開始できませんでした")
                    return@withContext
                }
                val current = boundService
                if (current != null) {
                    current.startSeparationJob(uriString = uriString, title = title, model = model)
                } else if (pendingSeparation != null) {
                    controller.showMessage("音源分離サービスの接続を待機中です")
                } else {
                    pendingSeparation = PendingSeparationRequest(uriString, title, model)
                    if (!bindSeparationService(ctx)) {
                        pendingSeparation = null
                        controller.showMessage("音源分離サービスに接続できませんでした")
                    }
                }
            }
        }
    }

    internal fun dispatchMiniBarAction(action: SeparationMiniBarAction) {
        val svc = boundService ?: return
        when (action) {
            SeparationMiniBarAction.PAUSE -> svc.pauseActiveJob()
            SeparationMiniBarAction.RESUME -> {
                if (!svc.canResumeActiveJob()) {
                    controller.showMessage("現在は音源分離を再開できません")
                    return
                }
                val ctx = appContext
                if (ctx != null) {
                    val started = runCatching {
                        ContextCompat.startForegroundService(ctx, SeparationForegroundService.createStartIntent(ctx))
                    }.isSuccess
                    if (!started) {
                        controller.showMessage("フォアグラウンドサービスを再開できませんでした")
                        return
                    }
                }
                svc.resumeActiveJob()
            }
            SeparationMiniBarAction.CANCEL -> svc.cancelActiveJob()
        }
    }

    private fun bindSeparationService(ctx: Context): Boolean {
        if (serviceBound) return true
        val intent = Intent(ctx, SeparationForegroundService::class.java)
        val ok = runCatching {
            ctx.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        serviceBound = ok
        return ok
    }

    private fun observeService(fgs: SeparationForegroundService) {
        serviceObserverJob?.cancel()
        serviceObserverJob = viewModelScope.launch {
            launch {
                fgs.bannerState.collect { banner ->
                    controller.updateSeparationBanner(banner)
                }
            }
            launch {
                fgs.jobEvents.collect { event ->
                    when (event) {
                        is SeparationJobEvent.Completed -> {
                            controller.showMessage("「${event.title}」の音源分離が完了しました")
                            refreshLibrary()
                        }
                        is SeparationJobEvent.Paused -> {
                            if (event.reason == com.miswolf.app.separation.PauseReason.THERMAL) {
                                controller.showMessage("端末温度上昇のため音源分離を一時停止しました")
                            }
                        }
                        is SeparationJobEvent.Failed -> {
                            controller.showMessage(event.message)
                        }
                        is SeparationJobEvent.Info -> {
                            controller.showMessage(event.message)
                        }
                    }
                }
            }
        }
    }

    fun handleMiniBarAction(action: SeparationMiniBarAction): SeparationBannerState? {
        val current = controller.uiState.value.separationBanner
        if (
            action == SeparationMiniBarAction.RESUME &&
            current != null &&
            (current.isThermalWaiting || current.thermalLevel == ThermalLevel.SEVERE || current.thermalLevel == ThermalLevel.MODERATE)
        ) {
            controller.onSyncEvent(KaraokeUiEvent.MiniBarAction(action))
            return current
        }
        val next = when (action) {
            SeparationMiniBarAction.PAUSE -> current?.copy(isPaused = true)
            SeparationMiniBarAction.RESUME -> current?.copy(isPaused = false)
            SeparationMiniBarAction.CANCEL -> null
        }
        controller.onSyncEvent(KaraokeUiEvent.MiniBarAction(action))
        controller.updateSeparationBanner(next)
        return next
    }

    fun onEvent(event: KaraokeUiEvent) {
        if (event is KaraokeUiEvent.OnSafUriSelected || event is KaraokeUiEvent.OnModelOnnxSelected) {
            viewModelScope.launch(Dispatchers.IO) {
                controller.onEvent(event)
            }
        } else {
            controller.onSyncEvent(event)
        }
    }

    override fun onCleared() {
        refreshJob?.cancel()
        serviceObserverJob?.cancel()
        pendingSeparation = null
        if (serviceBound) {
            serviceBound = false
            runCatching { appContext?.unbindService(serviceConnection) }
        }
        boundService = null
        super.onCleared()
    }

    companion object {
        private const val TAG = "KaraokeViewModel"
        private const val MAX_SONG_META_BYTES = 64L * 1024L

        private fun scanInstalledSongs(layout: MiswolfStorageLayout): List<SongListItem> {
            val songsDir = layout.songsDir
            if (!songsDir.isDirectory || Files.isSymbolicLink(songsDir.toPath())) return emptyList()
            val dirs = songsDir.listFiles() ?: return emptyList()
            val items = ArrayList<SongListItem>()
            for (dir in dirs) {
                if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) continue
                val metaFile = File(dir, MiswolfStorageLayout.META_JSON_FILE)
                if (!metaFile.isFile || Files.isSymbolicLink(metaFile.toPath())) continue
                if (metaFile.length() <= 0L || metaFile.length() > MAX_SONG_META_BYTES) continue
                val meta = runCatching {
                    ContractJson.strict.decodeFromString<SongMetaDto>(metaFile.readText(Charsets.UTF_8))
                }.getOrNull() ?: continue
                val songId = dir.name
                items.add(
                    SongListItem(
                        songId = songId,
                        title = meta.songId.ifBlank { songId },
                        durationMs = meta.durationMs.coerceAtLeast(0L),
                        hasCoverArt = File(dir, MiswolfStorageLayout.COVER_WEBP_FILE).let {
                            it.isFile && !Files.isSymbolicLink(it.toPath())
                        },
                        hasRefFeatures = File(dir, MiswolfStorageLayout.REF_FEATURES_BIN_FILE).let {
                            it.isFile && !Files.isSymbolicLink(it.toPath())
                        },
                    ),
                )
            }
            return items.sortedBy { it.title }
        }

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val safeAppContext = appContext.applicationContext
                val container = MiswolfApplication.containerFrom(safeAppContext)
                var viewModelRef: KaraokeViewModel? = null
                val controller = KaraokeStateController(
                    metadataResolver = { uriString ->
                        withContext(Dispatchers.IO) {
                            resolveSafAudioMetadata(safeAppContext, Uri.parse(uriString))
                        }
                    },
                    onStartSeparation = { metadata, title ->
                        DiagnosticRingLogger.shared.info(
                            TAG,
                            "Separation requested for $title (${metadata.durationMs} ms, root=${container.storageLayout.rootDir.path})",
                        )
                        viewModelRef?.requestStartSeparation(metadata.uri, title)
                    },
                    onMiniBarAction = { action ->
                        DiagnosticRingLogger.shared.info(TAG, "MiniBar action: $action")
                        viewModelRef?.dispatchMiniBarAction(action)
                    },
                    onImportModelPair = { manifestUri, onnxUri ->
                        val res = withContext(Dispatchers.IO) {
                            container.modelImportManager.importFromContentUris(
                                context = safeAppContext,
                                manifestUri = Uri.parse(manifestUri),
                                onnxUri = Uri.parse(onnxUri),
                            )
                        }
                        when (res) {
                            is ModelImportResult.Success -> {
                                viewModelRef?.refreshLibrary()
                                null
                            }
                            is ModelImportResult.Failure -> res.userMessage
                        }
                    },
                )
                return KaraokeViewModel(
                    controller = controller,
                    appContext = safeAppContext,
                    storageLayout = container.storageLayout,
                    modelImportManager = container.modelImportManager,
                ).also { viewModelRef = it } as T
            }
        }
    }
}

// -----------------------------------------------------------------------------
// SettingsViewModel
// -----------------------------------------------------------------------------

class SettingsViewModel(
    controllerFactory: (kotlinx.coroutines.CoroutineScope) -> SettingsStateController,
) : ViewModel() {
    constructor(controller: SettingsStateController) : this({ controller })

    private val controller: SettingsStateController = controllerFactory(viewModelScope)
    val uiState: StateFlow<SettingsUiState> = controller.uiState
    val effects: Flow<UiEffect> = controller.effects

    fun refreshUsage() {
        controller.refreshUsage()
    }

    fun onEvent(event: SettingsUiEvent) {
        controller.onEvent(event)
    }

    companion object {
        private const val PREFS_FILE_NAME = "app_preferences.json"
        private const val LRU_INDEX_FILE_NAME = "lru_index.json"

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val safeAppContext = appContext.applicationContext
                val container = MiswolfApplication.containerFrom(safeAppContext)
                return SettingsViewModel(
                    controllerFactory = { scope ->
                        SettingsStateController(
                            maintenance = container.cacheMaintenance,
                            isHtDemucsAvailable = isHtDemucsSupported(safeAppContext),
                            scope = scope,
                            ioDispatcher = Dispatchers.IO,
                        )
                    },
                ) as T
            }
        }

        fun createDefaultSettingsController(
            filesDir: File,
            isHtDemucsAvailable: Boolean = false,
            scope: kotlinx.coroutines.CoroutineScope? = null,
        ): SettingsStateController {
            val layout = MiswolfStorageLayout(filesDir)
            val leaseManager = ActiveTakeLeaseManager(layout)
            val lruStore = JsonFileLruIndexStore(File(layout.rootDir, LRU_INDEX_FILE_NAME))
            val lruManager = StorageLruManager(
                leaseManager = leaseManager,
                indexStore = lruStore,
            )
            val prefsStore = JsonFileAppPreferencesStore(File(layout.rootDir, PREFS_FILE_NAME))
            val maintenance = CacheMaintenanceController(
                layout = layout,
                leaseManager = leaseManager,
                lruManager = lruManager,
                prefsStore = prefsStore,
            )
            return SettingsStateController(
                maintenance = maintenance,
                isHtDemucsAvailable = isHtDemucsAvailable,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
            )
        }
    }
}

// -----------------------------------------------------------------------------
// GrowthViewModel
// -----------------------------------------------------------------------------

class GrowthViewModel(
    controllerFactory: (kotlinx.coroutines.CoroutineScope) -> GrowthStateController,
) : ViewModel() {
    constructor(controller: GrowthStateController) : this({ controller })

    private val controller: GrowthStateController = controllerFactory(viewModelScope)
    val uiState: StateFlow<GrowthUiState> = controller.uiState
    val effects: Flow<UiEffect> = controller.effects

    fun refreshHistory() {
        controller.refreshHistory()
    }

    fun onEvent(event: GrowthUiEvent) {
        controller.onEvent(event)
    }

    override fun onCleared() {
        controller.close()
        super.onCleared()
    }

    companion object {
        private const val LRU_INDEX_FILE_NAME = "lru_index.json"

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val container = MiswolfApplication.containerFrom(appContext)
                return GrowthViewModel(
                    controllerFactory = { scope ->
                        GrowthStateController(
                            repository = container.takeSummaryRepository,
                            lruManager = container.lruManager,
                            scope = scope,
                            ioDispatcher = Dispatchers.IO,
                        )
                    },
                ) as T
            }
        }

        fun createDefaultGrowthController(
            filesDir: File,
            scope: kotlinx.coroutines.CoroutineScope? = null,
        ): GrowthStateController {
            val layout = MiswolfStorageLayout(filesDir)
            val leaseManager = ActiveTakeLeaseManager(layout)
            val lruStore = JsonFileLruIndexStore(File(layout.rootDir, LRU_INDEX_FILE_NAME))
            val lruManager = StorageLruManager(
                leaseManager = leaseManager,
                indexStore = lruStore,
            )
            val repository = TakeSummaryRepository(
                layout = layout,
                lruManager = lruManager,
            )
            return GrowthStateController(
                repository = repository,
                lruManager = lruManager,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
            )
        }
    }
}

