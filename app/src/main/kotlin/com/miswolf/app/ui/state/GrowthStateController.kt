package com.miswolf.app.ui.state

import com.miswolf.app.storage.StorageLruManager
import com.miswolf.app.storage.StoredTakeRecord
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.navigation.DiagnosisRoute
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.domain.contracts.SingingMode
import com.miswolf.domain.contracts.Tier0Status
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class GrowthStateController(
    private val repository: TakeSummaryRepository,
    private val lruManager: StorageLruManager? = null,
    private val scope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    private val mutex = Mutex()
    private val syncLock = Any()
    private val eventChannel: Channel<GrowthUiEvent>? = if (scope != null) {
        Channel(Channel.UNLIMITED)
    } else {
        null
    }
    private var eventLoopJob: Job? = null

    private val _uiState: MutableStateFlow<GrowthUiState>
    val uiState: StateFlow<GrowthUiState>

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    init {
        if (scope != null && eventChannel != null) {
            _uiState = MutableStateFlow(GrowthUiState())
            uiState = _uiState.asStateFlow()
            eventLoopJob = scope.launch {
                for (event in eventChannel) {
                    mutex.withLock {
                        handleEventSuspending(event)
                    }
                }
            }
            eventChannel.trySend(GrowthUiEvent.RefreshHistory)
        } else {
            val initialState = buildState(repository.loadAllTakeRecords())
            _uiState = MutableStateFlow(initialState)
            uiState = _uiState.asStateFlow()
        }
    }

    override fun close() {
        eventLoopJob?.cancel()
        eventChannel?.close()
        _effects.close()
    }

    fun refreshHistory() {
        onEvent(GrowthUiEvent.RefreshHistory)
    }

    fun onEvent(event: GrowthUiEvent) {
        val channel = eventChannel
        if (channel != null) {
            channel.trySend(event)
        } else {
            synchronized(syncLock) {
                handleEventSync(event)
            }
        }
    }

    private suspend fun handleEventSuspending(event: GrowthUiEvent) {
        when (event) {
            GrowthUiEvent.RefreshHistory -> {
                val records = withContext(ioDispatcher) {
                    repository.loadAllTakeRecords()
                }
                _uiState.value = buildState(records)
            }

            is GrowthUiEvent.TogglePin -> {
                val feedback = withContext(ioDispatcher) {
                    performTogglePin(event.takeId)
                }
                val records = withContext(ioDispatcher) {
                    repository.loadAllTakeRecords()
                }
                _uiState.value = buildState(records)
                _effects.trySend(UiEffect.ShowSnackbar(feedback))
            }

            is GrowthUiEvent.SelectTake -> {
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
        }
    }

    private fun handleEventSync(event: GrowthUiEvent) {
        when (event) {
            GrowthUiEvent.RefreshHistory -> {
                _uiState.value = buildState(repository.loadAllTakeRecords())
            }

            is GrowthUiEvent.TogglePin -> {
                val feedback = performTogglePin(event.takeId)
                _uiState.value = buildState(repository.loadAllTakeRecords())
                _effects.trySend(UiEffect.ShowSnackbar(feedback))
            }

            is GrowthUiEvent.SelectTake -> {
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
        }
    }

    private fun performTogglePin(takeId: String): String {
        val manager = lruManager ?: return "音声データ退避済みのためピン留め対象外です"
        val nextPinned = manager.togglePinnedByTakeId(takeId)
            ?: return "音声データ退避済みのためピン留め対象外です"

        return if (nextPinned) {
            "音声データをピン留めしました"
        } else {
            "ピン留めを解除しました"
        }
    }

    private fun buildState(records: List<StoredTakeRecord>): GrowthUiState {
        val newestFirst = records.sortedWith(
            compareByDescending<StoredTakeRecord> { it.summary.createdAtUtc }
                .thenByDescending { it.summary.takeId },
        )

        val historyTakes = newestFirst.map { record ->
            val summary = record.summary
            val mode = summary.mode.toSingMode()
            HistoryTakeItem(
                takeId = summary.takeId,
                mode = mode,
                songId = summary.songId,
                songTitle = record.songTitle,
                createdAtUtc = summary.createdAtUtc,
                primaryScore = extractPrimaryScore(record),
                hasPcmAudio = record.hasPcmAudio,
                isPinned = record.isPinned,
                baselineSource = summary.baselineSource,
            )
        }

        val trendPoints = newestFirst
            .asReversed()
            .asSequence()
            .filter { it.summary.tier0Status != Tier0Status.REJECT }
            .map { record ->
                val summary = record.summary
                GrowthTrendPoint(
                    takeId = summary.takeId,
                    createdAtUtc = summary.createdAtUtc,
                    score = extractPrimaryScore(record),
                    mode = summary.mode.toSingMode(),
                )
            }
            .toList()

        return GrowthUiState(
            trendPoints = trendPoints,
            historyTakes = historyTakes,
        )
    }

    private fun extractPrimaryScore(record: StoredTakeRecord): Double {
        val raw = when (record.summary.mode) {
            SingingMode.KARAOKE -> record.summary.karaokeMetrics?.pitchMatchPct ?: 0.0
            SingingMode.SOLO -> record.summary.soloMetrics.pitchStabilityScore
        }
        return if (raw.isFinite()) raw.coerceIn(0.0, 100.0) else 0.0
    }

    private fun SingingMode.toSingMode(): SingMode = when (this) {
        SingingMode.SOLO -> SingMode.SOLO
        SingingMode.KARAOKE -> SingMode.KARAOKE
    }
}
