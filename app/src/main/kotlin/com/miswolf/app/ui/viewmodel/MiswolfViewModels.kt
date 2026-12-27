package com.miswolf.app.ui.viewmodel

import android.app.ActivityManager
import android.content.Context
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
import com.miswolf.app.diagnosis.CompareMixCalculator
import com.miswolf.app.diagnosis.DiagnosisAnalysisPipeline
import com.miswolf.app.diagnostics.DiagnosticRingLogger
import com.miswolf.app.diagnostics.MessageKeyResolver
import com.miswolf.app.karaoke.KaraokeGuideTrack
import com.miswolf.app.karaoke.LrcParser
import com.miswolf.app.karaoke.LrcTrack
import com.miswolf.app.karaoke.SafAudioMetadata
import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.MwStatus
import com.miswolf.app.nativebridge.NativeAudioEngineGateway
import com.miswolf.app.storage.ActiveTakeLeaseManager
import com.miswolf.app.storage.CacheMaintenanceController
import com.miswolf.app.storage.JsonFileAppPreferencesStore
import com.miswolf.app.storage.JsonFileLruIndexStore
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.StorageLruManager
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.canvas.SingCanvasFrameState
import com.miswolf.app.ui.components.DiagnosisWaveformHolder
import com.miswolf.app.ui.components.generateWaveformImageBitmap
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
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.runBlocking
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
) : ViewModel() {
    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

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
) : ViewModel() {
    constructor(savedStateHandle: SavedStateHandle) : this(
        savedStateHandle = savedStateHandle,
        gateway = NativeAudioEngineGateway(),
        leaseRegistry = MiswolfLeaseRegistryHolder.shared,
        logger = DiagnosticRingLogger.shared,
        storageLayout = null,
    )

    /**
     * High-frequency zero-allocation frame holder kept strictly outside `StateFlow`.
     */
    val frameState: SingCanvasFrameState = SingCanvasFrameState()

    private val resolver = MessageKeyResolver(logger)
    private val pollEventBuffer = IntArray(2)
    private val finalizeCounts = LongArray(4)
    private val finalizeRatios = FloatArray(6)

    private var engineHandle: Long = 0L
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
        if (engineHandle == 0L || !_uiState.value.isRecording) return
        val rc = gateway.pollRealtimeFrame(engineHandle, frameState.jniMediaFrame, frameState.jniPitch)
        if (rc != MwStatus.OK) return
        val mediaFramePos = frameState.jniMediaFrame[0]
        val dspFrameSeq = frameState.jniMediaFrame[1]
        val smoothedF0Midi = frameState.jniPitch[0]
        val voiced = frameState.jniPitch[1] > 0.5f
        val clipping = frameState.jniPitch[5] > 0.5f
        val discontinuity = frameState.jniPitch[6] > 0.5f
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
            latencyOffsetSamples = 0L,
            guideMidi = guideMidi,
            tuningOffsetCent = tuningOffsetCent,
            octaveShift = _uiState.value.octaveShift,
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
        currentMediaFrame = clampedMs * FRAMES_PER_MS
        if (engineHandle != 0L) {
            val status = gateway.seekMediaFrame(engineHandle, currentMediaFrame)
            if (status != MwStatus.OK) {
                emitEngineError(status)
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
                stopEventPolling()
                if (_uiState.value.isRecording && engineHandle != 0L) {
                    gateway.stopAndFinalize(engineHandle, finalizeCounts, finalizeRatios)
                }
                releaseLeaseSynchronously()
                _uiState.update { it.copy(isRecording = false) }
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

        if (engineHandle == 0L) {
            engineHandle = gateway.create(SAMPLE_RATE_HZ)
        }

        val startFrame = (_uiState.value.abLoopRangeMs?.first ?: 0L) * FRAMES_PER_MS
        val status = if (engineHandle != 0L) {
            when (_uiState.value.mode) {
                SingMode.SOLO -> {
                    val userPcmPath = runCatching {
                        val safeTakeId = MiswolfStorageLayout.requireSafeSegment(activeTakeId, "takeId")
                        storageLayout?.soloTakeUserPcmFile(safeTakeId)?.path ?: "take_$safeTakeId.pcm"
                    }.getOrNull()
                    if (userPcmPath != null) {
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
                        val safeTakeId = MiswolfStorageLayout.requireSafeSegment(activeTakeId, "takeId")
                        val layout = storageLayout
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
                    }.getOrNull()
                    if (resolvedPaths != null) {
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
            MwStatus.ERR_AUDIO_OPEN
        }

        if (status != MwStatus.OK) {
            releaseLeaseSynchronously()
            emitEngineError(status)
            return
        }

        currentMediaFrame = startFrame
        lastEmittedErrorCode = 0
        _uiState.update { it.copy(isRecording = true, audioError = null) }
        if (isUiStarted) {
            startEventPolling()
        }
    }

    private fun stopRecordingAndNavigate() {
        stopEventPolling()
        val status = if (engineHandle != 0L) {
            gateway.stopAndFinalize(engineHandle, finalizeCounts, finalizeRatios)
        } else {
            MwStatus.OK
        }
        releaseLeaseSynchronously()
        _uiState.update { it.copy(isRecording = false) }

        if (status != MwStatus.OK) {
            emitEngineError(status)
            return
        }

        _effects.trySend(
            UiEffect.NavigateTo(
                DiagnosisRoute(
                    takeId = activeTakeId,
                    mode = _uiState.value.mode,
                    songId = initialSongId,
                ),
            ),
        )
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
                            if (ev != 0 && ev != lastEmittedErrorCode) {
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
        loadLrcJob?.cancel()
        loadLrcJob = null
        stopEventPolling()
        releaseLeaseSynchronously()
        if (engineHandle != 0L) {
            gateway.destroy(engineHandle)
            engineHandle = 0L
        }
        super.onCleared()
    }

    companion object {
        private const val TAG = "SingViewModel"
        private const val LYRICS_LRC_FILE = "lyrics.lrc"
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
                val savedStateHandle = extras.createSavedStateHandle()
                val layout = MiswolfStorageLayout(appContext.applicationContext.filesDir)
                return SingViewModel(
                    savedStateHandle = savedStateHandle,
                    storageLayout = layout,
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
) : ViewModel() {
    constructor(savedStateHandle: SavedStateHandle) : this(
        savedStateHandle = savedStateHandle,
        gateway = NativeAudioEngineGateway(),
        leaseRegistry = MiswolfLeaseRegistryHolder.shared,
        logger = DiagnosticRingLogger.shared,
        storageLayout = null,
        takeSummaryRepository = null,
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

    private var engineHandle: Long = 0L
    private val activeLease = AtomicReference<LeaseToken?>(null)
    private var eventPollJob: Job? = null
    private var analysisJob: Job? = null
    private var loadPersistedSummaryJob: Job? = null
    private var totalDurationMs: Long = DEFAULT_TOTAL_DURATION_MS
    private var isAbLoopPlaying: Boolean = false
    private var lastEmittedErrorCode: Int = 0
    private var isUiStarted: Boolean = true

    private val _uiState = MutableStateFlow<DiagnosisUiState>(
        DiagnosisUiState.LoadingSkeleton(takeId = takeId, mode = mode),
    )
    val uiState: StateFlow<DiagnosisUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    init {
        acquireLease()
        if (takeId.isNotBlank() && takeSummaryRepository != null) {
            loadPersistedSummaryJob = viewModelScope.launch(Dispatchers.IO) {
                val record = runCatching {
                    takeSummaryRepository.loadSummary(takeId = takeId, mode = mode, songId = songId)
                }.getOrNull() ?: return@launch
                withContext(Dispatchers.Main.immediate) {
                    if (_uiState.value is DiagnosisUiState.LoadingSkeleton) {
                        val rejectReason = record.summary.tier0RejectReason
                        if (record.summary.tier0Status == Tier0Status.REJECT && rejectReason != null) {
                            _uiState.value = DiagnosisUiState.Tier0Rejected(
                                rejectReason = rejectReason,
                                actionHint = resolver.rejectGuidanceForReason(rejectReason).second,
                            )
                        } else {
                            if (savedStateHandle.get<Int>(KEY_OCTAVE_SHIFT) == null) {
                                savedStateHandle[KEY_OCTAVE_SHIFT] = record.summary.octaveShift
                            }
                            setReadySummary(
                                summary = record.summary,
                                totalDurationMs = record.summary.soloMetrics.voicedDurationMs.takeIf { it > 0L }
                                    ?: DEFAULT_TOTAL_DURATION_MS,
                                hasUserPcm = record.hasPcmAudio,
                                hasSongAudio = record.hasSongAudio,
                            )
                        }
                    }
                }
            }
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
                    lastEmittedErrorCode = 0
                    val started = startComparePlayback(0L)
                    if (started) {
                        if (isUiStarted) {
                            startEventPolling()
                        }
                        updateReady { it.copy(isPlaying = true) }
                    } else {
                        updateReady { it.copy(isPlaying = false) }
                    }
                } else {
                    stopPlaybackIfActive()
                    updateReady { it.copy(isPlaying = false) }
                }
            }

            is DiagnosisUiEvent.SeekTo -> {
                val frame = event.ms.coerceAtLeast(0L) * FRAMES_PER_MS
                if (engineHandle != 0L) {
                    val status = gateway.seekMediaFrame(engineHandle, frame)
                    if (status != MwStatus.OK) {
                        emitError(status)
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
                    val startFrame = (loopRange?.first ?: 0L) * FRAMES_PER_MS
                    lastEmittedErrorCode = 0
                    val started = startComparePlayback(startFrame)
                    if (started) {
                        if (engineHandle != 0L) {
                            gateway.seekMediaFrame(engineHandle, startFrame)
                        }
                        isAbLoopPlaying = true
                        waveformHolder.loopRangeMs.value = loopRange
                        if (isUiStarted) {
                            startEventPolling()
                        }
                        updateReady { it.copy(isPlaying = true) }
                    } else {
                        isAbLoopPlaying = false
                        waveformHolder.loopRangeMs.value = null
                        updateReady { it.copy(isPlaying = false) }
                    }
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

    private fun stopPlaybackIfActive() {
        stopEventPolling()
        isAbLoopPlaying = false
        waveformHolder.loopRangeMs.value = null
        if (engineHandle != 0L) {
            gateway.stopAndFinalize(engineHandle, stopCounts, stopRatios)
        }
    }

    private fun startComparePlayback(startFrame: Long): Boolean {
        if (engineHandle == 0L) {
            engineHandle = gateway.create(SAMPLE_RATE_HZ)
        }
        if (engineHandle == 0L) {
            emitError(MwStatus.ERR_AUDIO_OPEN)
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
            emitError(MwStatus.ERR_INVALID_ARG)
            return false
        }
        val status = gateway.startCompare(
            handle = engineHandle,
            instPcmPath = resolvedPaths.first,
            refVocalPcmPath = resolvedPaths.second,
            userPcmPath = resolvedPaths.third,
            startMediaFrame = startFrame,
        )
        if (status != MwStatus.OK) {
            emitError(status)
            return false
        }
        val ready = _uiState.value as? DiagnosisUiState.Ready
        if (ready != null) {
            applyCompareMix(ready.mixPreset, ready.lrSplit)
        }
        return true
    }

    private fun applyCompareMix(preset: CompareMixPreset, lrSplit: Boolean) {
        if (engineHandle == 0L) return
        val gains = CompareMixCalculator.computeMix(
            preset = preset,
            lrSplit = lrSplit,
            refRmsDbfs = refRmsDbfs,
            userRmsDbfs = userRmsDbfs,
        )
        val status = gateway.setCompareMix(
            handle = engineHandle,
            refWeight = gains.refWeight,
            userWeight = gains.userWeight,
            instWeight = gains.instWeight,
            lrSplit = gains.lrSplit,
        )
        if (status != MwStatus.OK) {
            emitError(status)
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
                            if (ev != 0 && ev != lastEmittedErrorCode) {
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
        loadPersistedSummaryJob?.cancel()
        loadPersistedSummaryJob = null
        analysisJob?.cancel()
        analysisJob = null
        stopPlaybackIfActive()
        waveformHolder.clear()
        releaseLeaseSynchronously()
        if (engineHandle != 0L) {
            gateway.destroy(engineHandle)
            engineHandle = 0L
        }
        super.onCleared()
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
                val savedStateHandle = extras.createSavedStateHandle()
                val layout = MiswolfStorageLayout(appContext.applicationContext.filesDir)
                return DiagnosisViewModel(
                    savedStateHandle = savedStateHandle,
                    storageLayout = layout,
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
) : ViewModel() {
    constructor() : this(
        gateway = NativeAudioEngineGateway(),
        logger = DiagnosticRingLogger.shared,
    )

    private val resolver = MessageKeyResolver(logger)
    private val metricsBuffer = FloatArray(11)
    private var engineHandle: Long = 0L
    private var calibrationJob: Job? = null

    private val _uiState = MutableStateFlow(CalibrationUiState())
    val uiState: StateFlow<CalibrationUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    fun onEvent(event: CalibrationUiEvent) {
        when (event) {
            is CalibrationUiEvent.StartPhase -> runPhase(event.phase)

            CalibrationUiEvent.SkipOptionalPhase -> {
                val current = _uiState.value.currentPhase
                when (current) {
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
                        applyCalibration()
                    }

                    else -> Unit
                }
            }

            is CalibrationUiEvent.UpdateManualLatency -> {
                val clamped = event.offsetSamples.coerceIn(MIN_LATENCY_OFFSET_SAMPLES, MAX_LATENCY_OFFSET_SAMPLES)
                _uiState.update { it.copy(latencyOffsetSamples = clamped) }
            }

            CalibrationUiEvent.ApplyAndClose -> applyCalibration()

            CalibrationUiEvent.Dismiss -> {
                _effects.trySend(UiEffect.NavigateBack)
            }
        }
    }

    private fun runPhase(phase: CalibrationPhase) {
        calibrationJob?.cancel()
        _uiState.update {
            it.copy(
                currentPhase = phase,
                phaseStatus = CalibrationPhaseStatus.Running,
            )
        }
        calibrationJob = viewModelScope.launch {
            if (engineHandle == 0L) {
                engineHandle = gateway.create(SAMPLE_RATE_HZ)
            }
            val status = if (engineHandle != 0L) {
                gateway.runCalibrationPhase(engineHandle, phase.ordinal + 1, metricsBuffer)
            } else {
                MwStatus.ERR_AUDIO_OPEN
            }

            when (status) {
                MwStatus.OK -> {
                    _uiState.update { current ->
                        when (phase) {
                            CalibrationPhase.SILENCE_NOISE_FLOOR -> current.copy(
                                phaseStatus = CalibrationPhaseStatus.Succeeded,
                                noiseFloorDbfs = metricsBuffer[0],
                                floorClampRatio = metricsBuffer[1],
                            )

                            CalibrationPhase.LATENCY_LOOPBACK -> {
                                val rawLatency = metricsBuffer[2]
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

                            CalibrationPhase.CHEST_BASELINE,
                            CalibrationPhase.FALSETTO_BASELINE,
                            -> current.copy(phaseStatus = CalibrationPhaseStatus.Succeeded)
                        }
                    }
                }

                MwStatus.ERR_CALIBRATION_LOW_SNR -> {
                    val hint = resolver.recoveryHintForStatus(status)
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
        if (engineHandle == 0L) {
            engineHandle = gateway.create(SAMPLE_RATE_HZ)
        }
        val status = if (engineHandle != 0L) {
            gateway.applyCalibration(
                handle = engineHandle,
                noiseFloorDbfs = state.noiseFloorDbfs,
                latencyOffsetSamples = state.latencyOffsetSamples,
            )
        } else {
            MwStatus.ERR_AUDIO_OPEN
        }
        if (status != MwStatus.OK) {
            val hint = resolver.recoveryHintForStatus(status)
            logger.warn(TAG, "applyCalibration failed ($status): $hint")
            _effects.trySend(UiEffect.ShowSnackbar(hint))
            return
        }
        _effects.trySend(UiEffect.NavigateBack)
    }

    override fun onCleared() {
        calibrationJob?.cancel()
        calibrationJob = null
        if (engineHandle != 0L) {
            gateway.destroy(engineHandle)
            engineHandle = 0L
        }
        super.onCleared()
    }

    companion object {
        private const val TAG = "CalibrationViewModel"
    }
}

// -----------------------------------------------------------------------------
// KaraokeViewModel
// -----------------------------------------------------------------------------

class KaraokeViewModel(
    private val controller: KaraokeStateController,
) : ViewModel() {
    val uiState: StateFlow<KaraokeUiState> = controller.uiState
    val effects: Flow<UiEffect> = controller.effects

    fun updateSongs(songs: List<SongListItem>) {
        controller.updateSongs(songs)
    }

    fun updateSeparationBanner(banner: SeparationBannerState?) {
        controller.updateSeparationBanner(banner)
    }

    fun handleMiniBarAction(action: SeparationMiniBarAction): SeparationBannerState? {
        val current = controller.uiState.value.separationBanner
        if (
            action == SeparationMiniBarAction.RESUME &&
            current != null &&
            (current.isThermalWaiting || current.thermalLevel == ThermalLevel.SEVERE)
        ) {
            controller.onEvent(KaraokeUiEvent.MiniBarAction(action))
            return current
        }
        val next = when (action) {
            SeparationMiniBarAction.PAUSE -> current?.copy(isPaused = true)
            SeparationMiniBarAction.RESUME -> current?.copy(isPaused = false)
            SeparationMiniBarAction.CANCEL -> null
        }
        controller.onEvent(KaraokeUiEvent.MiniBarAction(action))
        controller.updateSeparationBanner(next)
        return next
    }

    fun onEvent(event: KaraokeUiEvent) {
        if (event is KaraokeUiEvent.OnSafUriSelected) {
            viewModelScope.launch(Dispatchers.IO) {
                controller.onEvent(event)
            }
        } else {
            controller.onEvent(event)
        }
    }

    companion object {
        private const val TAG = "KaraokeViewModel"

        fun factory(appContext: Context): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val safeAppContext = appContext.applicationContext
                val layout = MiswolfStorageLayout(safeAppContext.filesDir)
                val controller = KaraokeStateController(
                    metadataResolver = { uriString ->
                        runBlocking(Dispatchers.IO) {
                            resolveSafAudioMetadata(safeAppContext, Uri.parse(uriString))
                        }
                    },
                    onStartSeparation = { metadata, title ->
                        DiagnosticRingLogger.shared.info(
                            TAG,
                            "Separation requested for $title (${metadata.durationMs} ms, root=${layout.rootDir.path})",
                        )
                    },
                    onMiniBarAction = { action ->
                        DiagnosticRingLogger.shared.info(TAG, "MiniBar action: $action")
                    },
                )
                return KaraokeViewModel(controller = controller) as T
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
                return SettingsViewModel(
                    controllerFactory = { scope ->
                        createDefaultSettingsController(
                            filesDir = safeAppContext.filesDir,
                            isHtDemucsAvailable = isHtDemucsSupported(safeAppContext),
                            scope = scope,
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
                val safeAppContext = appContext.applicationContext
                return GrowthViewModel(
                    controllerFactory = { scope ->
                        createDefaultGrowthController(
                            filesDir = safeAppContext.filesDir,
                            scope = scope,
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

