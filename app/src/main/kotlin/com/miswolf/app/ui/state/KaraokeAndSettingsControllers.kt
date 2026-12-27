package com.miswolf.app.ui.state

import com.miswolf.app.karaoke.ImportValidationResult
import com.miswolf.app.karaoke.KaraokeImportValidator
import com.miswolf.app.karaoke.SafAudioMetadata
import com.miswolf.app.storage.AppSettingsSnapshot
import com.miswolf.app.storage.CacheDeleteResult
import com.miswolf.app.storage.CacheMaintenanceController
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.navigation.SingRoute
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

class KaraokeStateController(
    private val metadataResolver: suspend (String) -> SafAudioMetadata?,
    private val onStartSeparation: (SafAudioMetadata, String) -> Unit = { _, _ -> },
    private val onMiniBarAction: (SeparationMiniBarAction) -> Unit = {},
    private val onImportModelPair: (suspend (manifestUri: String, onnxUri: String) -> String?)? = null,
) {
    @Volatile
    private var pendingManifestUri: String? = null

    private val _uiState = MutableStateFlow(KaraokeUiState())
    val uiState: StateFlow<KaraokeUiState> = _uiState.asStateFlow()

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    fun updateSongs(songs: List<SongListItem>) {
        _uiState.update { it.copy(songs = songs) }
    }

    fun updateSeparationBanner(banner: SeparationBannerState?) {
        _uiState.update { it.copy(separationBanner = banner) }
    }

    fun updateInstalledModels(models: List<InstalledModelSummary>) {
        _uiState.update { it.copy(installedModels = models) }
    }

    fun showMessage(message: String) {
        _effects.trySend(UiEffect.ShowSnackbar(message))
    }

    fun showImportError(message: String?) {
        _uiState.update { it.copy(importError = message) }
    }

    suspend fun onEvent(event: KaraokeUiEvent) {
        when (event) {
            is KaraokeUiEvent.OnModelOnnxSelected -> {
                val manifestUri = pendingManifestUri
                pendingManifestUri = null
                if (manifestUri.isNullOrBlank()) {
                    _uiState.update {
                        it.copy(importError = "先にモデルマニフェスト（JSON）を選択してください。")
                    }
                    return
                }
                val importer = onImportModelPair ?: return
                _uiState.update { it.copy(isImportingModel = true, importError = null) }
                try {
                    val err = importer(manifestUri, event.uri)
                    if (err != null) {
                        _uiState.update { it.copy(importError = err) }
                    } else {
                        _effects.trySend(UiEffect.ShowSnackbar("分離モデルを導入しました"))
                    }
                } finally {
                    _uiState.update { it.copy(isImportingModel = false) }
                }
            }

            is KaraokeUiEvent.OnSafUriSelected -> {
                val metadata = metadataResolver(event.uri)
                if (metadata == null) {
                    _uiState.update { it.copy(importError = "選択したファイルを読み込めませんでした。") }
                    return
                }
                when (val result = KaraokeImportValidator.validate(metadata)) {
                    is ImportValidationResult.Rejected -> {
                        _uiState.update { it.copy(importError = result.userMessage) }
                    }

                    is ImportValidationResult.Valid -> {
                        _uiState.update { it.copy(importError = null) }
                        onStartSeparation(result.metadata, result.sanitizedTitle)
                    }
                }
            }
            else -> onSyncEvent(event)
        }
    }

    fun onSyncEvent(event: KaraokeUiEvent) {
        when (event) {
            KaraokeUiEvent.ClickAddSong -> {
                _effects.trySend(UiEffect.LaunchSafAudioPicker)
            }

            KaraokeUiEvent.ClickImportModel -> {
                pendingManifestUri = null
                _effects.trySend(UiEffect.LaunchSafModelManifestPicker)
            }

            is KaraokeUiEvent.OnModelManifestSelected -> {
                pendingManifestUri = event.uri
                _effects.trySend(UiEffect.ShowSnackbar("次にモデル本体（.onnx）を選択してください"))
                _effects.trySend(UiEffect.LaunchSafModelOnnxPicker)
            }

            is KaraokeUiEvent.OnModelOnnxSelected -> {
                throw IllegalStateException("OnModelOnnxSelected must be dispatched via suspend onEvent()")
            }

            is KaraokeUiEvent.OnSafUriSelected -> {
                throw IllegalStateException("OnSafUriSelected must be dispatched via suspend onEvent()")
            }

            KaraokeUiEvent.DismissImportError -> {
                _uiState.update { it.copy(importError = null) }
            }

            is KaraokeUiEvent.ClickSong -> {
                _effects.trySend(
                    UiEffect.NavigateTo(
                        SingRoute(mode = SingMode.KARAOKE, songId = event.songId),
                    ),
                )
            }

            is KaraokeUiEvent.MiniBarAction -> {
                val banner = _uiState.value.separationBanner
                if (
                    event.action == SeparationMiniBarAction.RESUME &&
                    banner != null &&
                    (banner.isThermalWaiting || banner.thermalLevel == ThermalLevel.SEVERE || banner.thermalLevel == ThermalLevel.MODERATE)
                ) {
                    _effects.trySend(
                        UiEffect.ShowSnackbar("端末の温度が下がるまで再開できません。"),
                    )
                    return
                }
                onMiniBarAction(event.action)
            }
        }
    }
}

class SettingsStateController(
    private val maintenance: CacheMaintenanceController,
    private val isHtDemucsAvailable: Boolean,
    private val activeStagingDirsProvider: () -> Set<String> = { emptySet() },
    private val scope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val syncLock = Any()
    private val eventChannel: Channel<SettingsUiEvent>? = if (scope != null) {
        Channel(Channel.UNLIMITED)
    } else {
        null
    }

    private val _uiState: MutableStateFlow<SettingsUiState>
    val uiState: StateFlow<SettingsUiState>

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects: Flow<UiEffect> = _effects.receiveAsFlow()

    init {
        val loaded = loadAndNormalizeSettings()
        val usage = maintenance.computeUsage()
        _uiState = MutableStateFlow(
            SettingsUiState(
                selectedModelId = loaded.selectedModelId,
                isHtDemucsAvailable = isHtDemucsAvailable,
                cacheLimitMib = loaded.cacheLimitMib,
                usedCacheBytes = usage.usedCacheBytes,
                tempFilesBytes = usage.tempFilesBytes,
                separatedAudioBytes = usage.separatedAudioBytes,
            ),
        )
        uiState = _uiState.asStateFlow()

        if (scope != null && eventChannel != null) {
            scope.launch {
                for (event in eventChannel) {
                    mutex.withLock {
                        handleEventSuspending(event)
                    }
                }
            }
        }
    }

    fun refreshUsage() {
        val activeScope = scope
        if (activeScope != null) {
            activeScope.launch {
                mutex.withLock {
                    val (loaded, usage) = withContext(ioDispatcher) {
                        loadAndNormalizeSettings() to maintenance.computeUsage()
                    }
                    _uiState.update {
                        it.copy(
                            selectedModelId = loaded.selectedModelId,
                            cacheLimitMib = loaded.cacheLimitMib,
                            usedCacheBytes = usage.usedCacheBytes,
                            tempFilesBytes = usage.tempFilesBytes,
                            separatedAudioBytes = usage.separatedAudioBytes,
                        )
                    }
                }
            }
        } else {
            synchronized(syncLock) {
                val loaded = loadAndNormalizeSettings()
                val usage = maintenance.computeUsage()
                _uiState.update {
                    it.copy(
                        selectedModelId = loaded.selectedModelId,
                        cacheLimitMib = loaded.cacheLimitMib,
                        usedCacheBytes = usage.usedCacheBytes,
                        tempFilesBytes = usage.tempFilesBytes,
                        separatedAudioBytes = usage.separatedAudioBytes,
                    )
                }
            }
        }
    }

    fun onEvent(event: SettingsUiEvent) {
        val channel = eventChannel
        if (channel != null) {
            channel.trySend(event)
        } else {
            synchronized(syncLock) {
                handleEventSync(event)
            }
        }
    }

    private suspend fun handleEventSuspending(event: SettingsUiEvent) {
        when (event) {
            is SettingsUiEvent.SelectModel -> {
                when (event.modelId) {
                    AppSettingsSnapshot.MODEL_UMXHQ -> {
                        updateAndPersistModelSuspending(AppSettingsSnapshot.MODEL_UMXHQ)
                    }

                    AppSettingsSnapshot.MODEL_HTDEMUCS -> {
                        if (!isHtDemucsAvailable) {
                            _effects.trySend(
                                UiEffect.ShowSnackbar("この端末では htdemucs を利用できません（RAM 6GB 以上が必要）。"),
                            )
                            return
                        }
                        updateAndPersistModelSuspending(AppSettingsSnapshot.MODEL_HTDEMUCS)
                    }

                    else -> return
                }
            }

            is SettingsUiEvent.SelectCacheLimit -> {
                if (
                    event.cacheLimitMib != AppSettingsSnapshot.CACHE_LIMIT_512_MIB &&
                    event.cacheLimitMib != AppSettingsSnapshot.CACHE_LIMIT_1024_MIB
                ) {
                    return
                }
                val current = _uiState.value
                val nextSnapshot = AppSettingsSnapshot(
                    selectedModelId = current.selectedModelId,
                    cacheLimitMib = event.cacheLimitMib,
                )
                val saved = withContext(ioDispatcher) {
                    trySaveSettings(nextSnapshot)
                }
                if (saved) {
                    _uiState.update { it.copy(cacheLimitMib = event.cacheLimitMib) }
                } else {
                    _effects.trySend(UiEffect.ShowSnackbar("設定の保存に失敗しました。"))
                }
            }

            is SettingsUiEvent.RequestDelete -> {
                if (_uiState.value.isDeleting) return
                _uiState.update { it.copy(pendingDeleteTarget = event.target) }
            }

            SettingsUiEvent.DismissDelete -> {
                if (_uiState.value.isDeleting) return
                _uiState.update { it.copy(pendingDeleteTarget = null) }
            }

            SettingsUiEvent.ConfirmDelete -> {
                val state = _uiState.value
                val target = state.pendingDeleteTarget ?: return
                if (state.isDeleting) return

                _uiState.update { it.copy(isDeleting = true) }
                val result: CacheDeleteResult
                try {
                    result = withContext(ioDispatcher) {
                        executeDelete(target)
                    }
                } finally {
                    val usage = withContext(ioDispatcher) { maintenance.computeUsage() }
                    _uiState.update {
                        it.copy(
                            pendingDeleteTarget = null,
                            isDeleting = false,
                            usedCacheBytes = usage.usedCacheBytes,
                            tempFilesBytes = usage.tempFilesBytes,
                            separatedAudioBytes = usage.separatedAudioBytes,
                        )
                    }
                }
                _effects.trySend(UiEffect.ShowSnackbar(formatDeleteMessage(target, result)))
            }
        }
    }

    private fun handleEventSync(event: SettingsUiEvent) {
        when (event) {
            is SettingsUiEvent.SelectModel -> {
                when (event.modelId) {
                    AppSettingsSnapshot.MODEL_UMXHQ -> {
                        updateAndPersistModelSync(AppSettingsSnapshot.MODEL_UMXHQ)
                    }

                    AppSettingsSnapshot.MODEL_HTDEMUCS -> {
                        if (!isHtDemucsAvailable) {
                            _effects.trySend(
                                UiEffect.ShowSnackbar("この端末では htdemucs を利用できません（RAM 6GB 以上が必要）。"),
                            )
                            return
                        }
                        updateAndPersistModelSync(AppSettingsSnapshot.MODEL_HTDEMUCS)
                    }

                    else -> return
                }
            }

            is SettingsUiEvent.SelectCacheLimit -> {
                if (
                    event.cacheLimitMib != AppSettingsSnapshot.CACHE_LIMIT_512_MIB &&
                    event.cacheLimitMib != AppSettingsSnapshot.CACHE_LIMIT_1024_MIB
                ) {
                    return
                }
                val current = _uiState.value
                val nextSnapshot = AppSettingsSnapshot(
                    selectedModelId = current.selectedModelId,
                    cacheLimitMib = event.cacheLimitMib,
                )
                if (trySaveSettings(nextSnapshot)) {
                    _uiState.update { it.copy(cacheLimitMib = event.cacheLimitMib) }
                } else {
                    _effects.trySend(UiEffect.ShowSnackbar("設定の保存に失敗しました。"))
                }
            }

            is SettingsUiEvent.RequestDelete -> {
                if (_uiState.value.isDeleting) return
                _uiState.update { it.copy(pendingDeleteTarget = event.target) }
            }

            SettingsUiEvent.DismissDelete -> {
                if (_uiState.value.isDeleting) return
                _uiState.update { it.copy(pendingDeleteTarget = null) }
            }

            SettingsUiEvent.ConfirmDelete -> {
                val state = _uiState.value
                val target = state.pendingDeleteTarget ?: return
                if (state.isDeleting) return

                _uiState.update { it.copy(isDeleting = true) }
                val result: CacheDeleteResult
                try {
                    result = executeDelete(target)
                } finally {
                    val usage = maintenance.computeUsage()
                    _uiState.update {
                        it.copy(
                            pendingDeleteTarget = null,
                            isDeleting = false,
                            usedCacheBytes = usage.usedCacheBytes,
                            tempFilesBytes = usage.tempFilesBytes,
                            separatedAudioBytes = usage.separatedAudioBytes,
                        )
                    }
                }
                _effects.trySend(UiEffect.ShowSnackbar(formatDeleteMessage(target, result)))
            }
        }
    }

    private fun executeDelete(target: DeleteTarget): CacheDeleteResult = when (target) {
        DeleteTarget.TEMP_FILES -> maintenance.deleteTempFiles(
            activeStagingDirNames = activeStagingDirsProvider(),
        )
        DeleteTarget.SEPARATED_AUDIO -> maintenance.deleteSeparatedAudio()
    }

    private suspend fun updateAndPersistModelSuspending(modelId: String) {
        val current = _uiState.value
        val nextSnapshot = AppSettingsSnapshot(
            selectedModelId = modelId,
            cacheLimitMib = current.cacheLimitMib,
        )
        val saved = withContext(ioDispatcher) {
            trySaveSettings(nextSnapshot)
        }
        if (saved) {
            _uiState.update { it.copy(selectedModelId = modelId) }
        } else {
            _effects.trySend(UiEffect.ShowSnackbar("設定の保存に失敗しました。"))
        }
    }

    private fun updateAndPersistModelSync(modelId: String) {
        val current = _uiState.value
        val nextSnapshot = AppSettingsSnapshot(
            selectedModelId = modelId,
            cacheLimitMib = current.cacheLimitMib,
        )
        if (trySaveSettings(nextSnapshot)) {
            _uiState.update { it.copy(selectedModelId = modelId) }
        } else {
            _effects.trySend(UiEffect.ShowSnackbar("設定の保存に失敗しました。"))
        }
    }

    private fun loadAndNormalizeSettings(): AppSettingsSnapshot {
        val loaded = maintenance.loadSettings()
        return if (!isHtDemucsAvailable && loaded.selectedModelId == AppSettingsSnapshot.MODEL_HTDEMUCS) {
            val normalized = loaded.copy(selectedModelId = AppSettingsSnapshot.MODEL_UMXHQ)
            trySaveSettings(normalized)
            normalized
        } else {
            loaded
        }
    }

    private fun trySaveSettings(snapshot: AppSettingsSnapshot): Boolean = try {
        maintenance.saveSettings(snapshot)
        true
    } catch (e: Exception) {
        System.err.println(
            "SettingsStateController: failed to save settings (${e.message ?: e::class.java.simpleName})",
        )
        false
    }

    private fun formatDeleteMessage(target: DeleteTarget, result: CacheDeleteResult): String {
        val freedMib = String.format(
            Locale.ROOT,
            "%.1f",
            result.bytesFreed.toDouble() / CacheMaintenanceController.BYTES_PER_MIB.toDouble(),
        )
        val label = when (target) {
            DeleteTarget.TEMP_FILES -> "一時ファイル"
            DeleteTarget.SEPARATED_AUDIO -> "分離済み音源"
        }
        val base = if (result.deletedFiles == 0) {
            "${label}の削除対象はありませんでした。"
        } else {
            "${label}を${result.deletedFiles}件削除しました（${freedMib} MiB 解放）。"
        }
        val withSkipped = if (result.skippedLeasedSongIds.isEmpty()) {
            base
        } else {
            "${base}使用中の曲 ${result.skippedLeasedSongIds.size}件はスキップしました。"
        }
        return if (result.failedCount > 0) {
            "${withSkipped}${result.failedCount}件の削除に失敗しました。"
        } else {
            withSkipped
        }
    }
}
