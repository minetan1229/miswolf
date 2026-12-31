package com.miswolf.app.separation

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.miswolf.app.MiswolfApplication
import com.miswolf.app.R
import com.miswolf.app.diagnostics.DiagnosticRingLogger
import com.miswolf.app.storage.LruEntry
import com.miswolf.app.storage.LruItemKind
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.ThermalLevel as UiThermalLevel
import com.miswolf.separation.OrtSessionHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

sealed interface SeparationJobEvent {
    data class Completed(val songId: String, val title: String) : SeparationJobEvent
    data class Paused(val title: String, val reason: PauseReason) : SeparationJobEvent
    data class Failed(val title: String, val message: String) : SeparationJobEvent
    data class Info(val message: String) : SeparationJobEvent
}

private data class ResumableSeparationJob(
    val jobId: Long,
    val jobKey: String,
    val uriString: String,
    val title: String,
    val model: InstalledModelInfo,
    val inputSha256: String,
)

/**
 * Android 14/15 compliant Foreground Service for background vocal separation per DD-5 §4.
 *
 * - API 35+: `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`
 * - API 29-34: `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC`
 * - Holds a timed `PARTIAL_WAKE_LOCK` (max 20 min) released unconditionally in `finally`,
 *   `onTimeout`, `finishService`, and `onDestroy`.
 * - Exposes [bannerState] and [jobEvents] to UI via [LocalBinder].
 * - Handles `onTimeout(startId, fgsType)` non-blockingly (< 500ms) and calls `stopSelf(startId)`.
 * - Handles `onTrimMemory(level)` by delegating safe checkpoint pause and cache eviction.
 * - Catches `ForegroundServiceStartNotAllowedException` (API 31+) cleanly.
 */
class SeparationForegroundService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wakeLockGuard = Any()
    private val jobLock = Any()
    private var partialWakeLock: PowerManager.WakeLock? = null
    private var cachedNotificationManager: NotificationManager? = null
    private var cachedNotificationCompat: NotificationManagerCompat? = null
    private var lastNotifiedPercent: Int = -1
    private var lastNotifyElapsedMs: Long = 0L

    private val jobIdSeq = AtomicLong(1L)
    private var jobGeneration: Long = 0L
    private var lastLaunchedJob: Job? = null
    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeSessionScope: SeparationSessionScope? = null


    @Volatile
    private var resumableJob: ResumableSeparationJob? = null

    private val _bannerState = MutableStateFlow<SeparationBannerState?>(null)
    val bannerState: StateFlow<SeparationBannerState?> = _bannerState.asStateFlow()

    private val _jobEvents = MutableSharedFlow<SeparationJobEvent>(extraBufferCapacity = 8)
    val jobEvents: SharedFlow<SeparationJobEvent> = _jobEvents.asSharedFlow()

    inner class LocalBinder : Binder() {
        fun getService(): SeparationForegroundService = this@SeparationForegroundService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        cachedNotificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        cachedNotificationCompat = NotificationManagerCompat.from(this)
        ensureNotificationChannel()
    }

    override fun onDestroy() {
        activeSessionScope?.markPaused(PauseReason.USER_PAUSE)
        activeJob?.cancel()
        activeJob = null
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            cancelActiveJob()
            releaseWakeLock()
            stopForegroundCompat()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val notification = buildNotification(progressPercent = null, title = null)
        val fgsType = resolveForegroundServiceType()

        val started = try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType,
            )
            true
        } catch (e: Exception) {
            val fallbackReason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                "ForegroundServiceStartNotAllowedException"
            } else {
                "Failed to enter foreground state"
            }
            DiagnosticRingLogger.shared.warn(TAG, "FGS start denied: ${e.message ?: fallbackReason}")
            _jobEvents.tryEmit(
                SeparationJobEvent.Failed(
                    title = "",
                    message = "バックグラウンド分離サービスを開始できませんでした",
                ),
            )
            stopSelf(startId)
            false
        }

        if (!started) {
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    /**
     * Starts a new separation job on the service scope, coordinating with
     * [AudioSeparationExclusivityCoordinator], [ThermalGovernor], and [SeparationOrchestrator].
     */
    fun startSeparationJob(
        uriString: String,
        title: String,
        model: InstalledModelInfo,
    ) {
        synchronized(jobLock) {
            if (activeJob?.isActive == true) {
                _jobEvents.tryEmit(SeparationJobEvent.Info("別の音源分離がすでに実行中です"))
                return
            }
            val jobId = jobIdSeq.getAndIncrement()
            val jobKey = "job_${jobId}_${System.currentTimeMillis()}"
            launchSeparationInternalLocked(
                jobId = jobId,
                jobKey = jobKey,
                uriString = uriString,
                title = title,
                model = model,
                precomputedSha256 = null,
            )
        }
    }

    fun canResumeActiveJob(): Boolean {
        synchronized(jobLock) {
            if (activeJob?.isActive == true) return false
            if (resumableJob == null) return false
        }
        val container = MiswolfApplication.containerFrom(applicationContext)
        val thermal = container.thermalGovernor.thermalLevel.value
        return thermal != ThermalLevel.SEVERE && thermal != ThermalLevel.MODERATE
    }

    fun pauseActiveJob() {
        val session = activeSessionScope
        if (session != null) {
            session.markPaused(PauseReason.USER_PAUSE)
            val current = _bannerState.value
            if (current != null) {
                val paused = current.copy(isPaused = true)
                _bannerState.value = paused
                updateStatusNotification(
                    getString(R.string.separation_notification_paused, paused.progressPct),
                    paused.progressPct,
                )
            }
        }
    }

    fun resumeActiveJob() {
        val container = MiswolfApplication.containerFrom(applicationContext)
        val thermal = container.thermalGovernor.thermalLevel.value
        if (thermal == ThermalLevel.SEVERE || thermal == ThermalLevel.MODERATE) {
            _jobEvents.tryEmit(SeparationJobEvent.Info("端末温度が下がるまで再開できません"))
            return
        }
        val canPromote = synchronized(jobLock) {
            activeJob?.isActive != true && resumableJob != null
        }
        if (!canPromote) return
        val promoted = try {
            ContextCompat.startForegroundService(this, createStartIntent(this))
            true
        } catch (e: Exception) {
            DiagnosticRingLogger.shared.warn(TAG, "Failed to re-promote FGS on resume: ${e.message}")
            _jobEvents.tryEmit(
                SeparationJobEvent.Failed(
                    title = resumableJob?.title.orEmpty(),
                    message = "バックグラウンド分離サービスを再開できませんでした",
                ),
            )
            false
        }
        if (!promoted) return
        synchronized(jobLock) {
            if (activeJob?.isActive == true) return
            val saved = resumableJob ?: return
            launchSeparationInternalLocked(
                jobId = saved.jobId,
                jobKey = saved.jobKey,
                uriString = saved.uriString,
                title = saved.title,
                model = saved.model,
                precomputedSha256 = saved.inputSha256,
            )
        }
    }

    fun cancelActiveJob() {
        val jobToCancel: Job?
        val saved: ResumableSeparationJob?
        val cancelGen: Long
        synchronized(jobLock) {
            jobGeneration += 1L
            cancelGen = jobGeneration
            activeSessionScope?.markPaused(PauseReason.USER_PAUSE)
            activeSessionScope = null
            saved = resumableJob
            resumableJob = null
            jobToCancel = activeJob
            activeJob = null
            if (jobToCancel != null) {
                lastLaunchedJob = jobToCancel
            }
        }
        _bannerState.value = null
        val container = MiswolfApplication.containerFrom(applicationContext)
        container.appScope.launch(NonCancellable + Dispatchers.IO) {
            try {
                runCatching { jobToCancel?.cancelAndJoin() }
                if (saved != null) {
                    runCatching { container.storageLayout.jobStagingDir(saved.jobKey).deleteRecursively() }
                }
            } finally {
                val stillCancelled = synchronized(jobLock) { jobGeneration == cancelGen }
                if (stillCancelled) {
                    releaseWakeLock()
                    finishService()
                }
            }
        }
    }

    private fun launchSeparationInternalLocked(
        jobId: Long,
        jobKey: String,
        uriString: String,
        title: String,
        model: InstalledModelInfo,
        precomputedSha256: String?,
    ) {
        val container = MiswolfApplication.containerFrom(applicationContext)
        val myGen = ++jobGeneration
        val previousJob = lastLaunchedJob
        val launched = serviceScope.launch {
            runCatching { previousJob?.cancelAndJoin() }
            val stillCurrentBeforeStart = synchronized(jobLock) { jobGeneration == myGen }
            if (!stillCurrentBeforeStart) {
                return@launch
            }
            val startResult = container.exclusivityCoordinator.requestStartSeparation(jobKey)
            val sessionScope = when (startResult) {
                is SeparationStartResult.Started -> startResult.sessionScope
                SeparationStartResult.DeferredAudioActive -> {
                    _jobEvents.tryEmit(
                        SeparationJobEvent.Info("録音または再生の終了後に音源分離を開始してください"),
                    )
                    val isOwner = synchronized(jobLock) { jobGeneration == myGen }
                    if (isOwner) {
                        finishService()
                    }
                    return@launch
                }
                SeparationStartResult.AlreadyRunning -> {
                    _jobEvents.tryEmit(SeparationJobEvent.Info("別の音源分離が実行中です"))
                    return@launch
                }
            }
            val installedScope = synchronized(jobLock) {
                if (jobGeneration == myGen) {
                    activeSessionScope = sessionScope
                    true
                } else {
                    false
                }
            }
            if (!installedScope) {
                withContext(NonCancellable) {
                    container.exclusivityCoordinator.onSeparationStopped()
                }
                return@launch
            }

            val thermalGovernor = container.thermalGovernor
            thermalGovernor.register()
            acquireWakeLock()

            var outcome: SeparationOutcome? = null
            try {
                _bannerState.value = SeparationBannerState(
                    jobId = jobId,
                    title = title,
                    progressPct = 0,
                    isPaused = false,
                    isThermalWaiting = false,
                    thermalLevel = toUiThermalLevel(thermalGovernor.thermalLevel.value),
                )
                updateProgressNotification(0, 100, title)

                val uri = Uri.parse(uriString)
                val inputSha256 = precomputedSha256 ?: computeUriSha256(uri)
                if (inputSha256 == null) {
                    _bannerState.value = null
                    _jobEvents.tryEmit(
                        SeparationJobEvent.Failed(title, "音声ファイルを読み込めませんでした"),
                    )
                    return@launch
                }

                resumableJob = ResumableSeparationJob(
                    jobId = jobId,
                    jobKey = jobKey,
                    uriString = uriString,
                    title = title,
                    model = model,
                    inputSha256 = inputSha256,
                )

                val layout = container.storageLayout
                val stagingDir = layout.jobStagingDir(jobKey)
                val memoryProvider = AndroidDeviceMemoryProvider(applicationContext)
                val sessionFactory = AndroidOrtSessionFactory()
                val storageProvider = AvailableStorageProvider { dir ->
                    val probe = if (dir.exists()) dir else (dir.parentFile ?: layout.rootDir)
                    probe.usableSpace
                }

                val orchestrator = SeparationOrchestrator(
                    audioEngine = container.audioGateway,
                    storageProvider = storageProvider,
                    sessionHolderFactory = { manifest ->
                        OrtSessionHolder(
                            manifest = manifest,
                            modelPath = model.modelFile.absolutePath,
                            memoryProvider = memoryProvider,
                            sessionFactory = sessionFactory,
                            modelsRootDir = layout.modelsDir,
                        )
                    },
                    checkpointStore = SeparationCheckpointStore(),
                    pauseController = object : SeparationPauseController {
                        override fun pauseReasonOrNull(): PauseReason? {
                            return if (sessionScope.pauseSignal.get()) {
                                sessionScope.pauseReason.get() ?: PauseReason.USER_PAUSE
                            } else {
                                null
                            }
                        }

                        override fun onNativeJobChanged(nativeJobId: Long) {
                            sessionScope.activeNativeJobId.set(nativeJobId)
                        }

                        override fun onActiveHolderChanged(holder: OrtSessionHolder?) {
                            sessionScope.activeOrtHolder.set(holder)
                            if (holder != null && sessionScope.pauseReason.get() == PauseReason.TIMEOUT) {
                                runCatching { holder.requestTerminate() }
                            }
                        }
                    },
                    thermalAdvisor = ThermalThrottleAdvisor {
                        val level = thermalGovernor.thermalLevel.value
                        when (level) {
                            ThermalLevel.NORMAL -> SeparationThermalAction.NORMAL
                            ThermalLevel.LIGHT -> SeparationThermalAction.LIGHT
                            ThermalLevel.MODERATE -> SeparationThermalAction.PAUSE
                            ThermalLevel.SEVERE -> SeparationThermalAction.SEVERE_STOP
                        }
                    },
                    onProgress = { completed, total ->
                        val pct = if (total > 0) {
                            ((completed.toLong() * 100L) / total.toLong()).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        val uiThermal = toUiThermalLevel(thermalGovernor.thermalLevel.value)
                        _bannerState.value = SeparationBannerState(
                            jobId = jobId,
                            title = title,
                            progressPct = pct,
                            isPaused = false,
                            isThermalWaiting = uiThermal == UiThermalLevel.MODERATE || uiThermal == UiThermalLevel.SEVERE,
                            thermalLevel = uiThermal,
                        )
                        updateProgressNotification(completed, total, title)
                    },
                )

                val request = SeparationRequest(
                    jobId = jobId,
                    jobKey = jobKey,
                    stagingDir = stagingDir,
                    songsRootDir = layout.songsDir,
                    manifest = model.manifest,
                    expectedInputSha256 = inputSha256,
                    deletingRootDir = layout.deletingDir,
                )

                outcome = orchestrator.run(request) {
                    MediaCodecSequentialDecoder.openFromUri(applicationContext, uri, inputSha256)
                }

                when (val res = outcome) {
                    is SeparationOutcome.Completed -> {
                        resumableJob = null
                        runCatching { stagingDir.deleteRecursively() }
                        registerCompletedSongInLru(container, res.songId, res.songDir)
                        _bannerState.value = null
                        _jobEvents.tryEmit(SeparationJobEvent.Completed(res.songId, title))
                    }
                    is SeparationOutcome.Paused -> {
                        val currentPct = _bannerState.value?.progressPct ?: 0
                        val uiThermal = toUiThermalLevel(thermalGovernor.thermalLevel.value)
                        val thermalWait = res.reason == PauseReason.THERMAL
                        _bannerState.value = SeparationBannerState(
                            jobId = jobId,
                            title = title,
                            progressPct = currentPct,
                            isPaused = true,
                            isThermalWaiting = thermalWait,
                            thermalLevel = uiThermal,
                        )
                        val notifText = if (thermalWait) {
                            getString(R.string.separation_notification_thermal_waiting, currentPct)
                        } else {
                            getString(R.string.separation_notification_paused, currentPct)
                        }
                        updateStatusNotification(notifText, currentPct)
                        _jobEvents.tryEmit(SeparationJobEvent.Paused(title, res.reason))
                    }
                    is SeparationOutcome.Failed -> {
                        resumableJob = null
                        _bannerState.value = null
                        DiagnosticRingLogger.shared.warn(
                            TAG,
                            "Separation failed (code=${res.statusCode}): ${res.message}",
                        )
                        _jobEvents.tryEmit(
                            SeparationJobEvent.Failed(
                                title = title,
                                message = "音源分離に失敗しました（コード: ${res.statusCode}）",
                            ),
                        )
                    }
                    null -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticRingLogger.shared.warn(TAG, "Unexpected separation error: ${e.message}")
                resumableJob = null
                _bannerState.value = null
                _jobEvents.tryEmit(
                    SeparationJobEvent.Failed(title, "音源分離中に予期しないエラーが発生しました"),
                )
            } finally {
                val isStillOwner = synchronized(jobLock) {
                    if (activeSessionScope === sessionScope) {
                        activeSessionScope = null
                    }
                    val owner = jobGeneration == myGen
                    if (owner) {
                        activeJob = null
                    }
                    owner
                }
                withContext(NonCancellable) {
                    container.exclusivityCoordinator.onSeparationStopped()
                }
                thermalGovernor.unregister()
                releaseWakeLock()
                if (isStillOwner) {
                    if (outcome !is SeparationOutcome.Paused) {
                        finishService()
                    } else {
                        stopForegroundCompat(removeNotification = false)
                    }
                }
            }
        }
        activeJob = launched
        lastLaunchedJob = launched
    }

    private suspend fun computeUriSha256(uri: Uri): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            contentResolver.openInputStream(uri)?.use { stream ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    total += read.toLong()
                    if (total > MAX_INPUT_AUDIO_BYTES) {
                        DiagnosticRingLogger.shared.warn(TAG, "Input audio exceeds cap: $total bytes")
                        return null
                    }
                    digest.update(buffer, 0, read)
                }
            } ?: return null
            if (total <= 0L) return null
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun registerCompletedSongInLru(
        container: com.miswolf.app.MiswolfAppContainer,
        songId: String,
        songDir: File,
    ) {
        runCatching {
            val largeFiles = listOf(
                File(songDir, MiswolfStorageLayout.INST_PCM_FILE),
                File(songDir, MiswolfStorageLayout.REF_VOCAL_PCM_FILE),
                File(songDir, MiswolfStorageLayout.REF_FEATURES_BIN_FILE),
            ).filter { it.isFile }
            val totalBytes = largeFiles.sumOf { it.length().coerceAtLeast(0L) }
            container.lruManager.upsert(
                LruEntry(
                    key = "song:$songId",
                    kind = LruItemKind.SONG_LARGE_SET,
                    songId = songId,
                    takeId = null,
                    sizeBytes = totalBytes,
                    lastAccessedUtcMs = System.currentTimeMillis(),
                    isPinned = false,
                    targetFiles = largeFiles,
                ),
            )
        }
    }

    /**
     * API 35+ mediaProcessing/dataSync quota timeout callback.
     * MUST remain non-blocking (< 500ms) with zero fsync or chunk-completion waiting per DD-5 §4.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val scopeToPause = synchronized(jobLock) {
            jobGeneration += 1L
            val scope = activeSessionScope
            activeSessionScope = null
            activeJob = null
            scope
        }
        try {
            scopeToPause?.markPaused(PauseReason.TIMEOUT)
            val nativeJobId = scopeToPause?.activeNativeJobId?.get() ?: 0L
            if (nativeJobId != 0L) {
                runCatching { MiswolfApplication.containerFrom(applicationContext).audioGateway.cancelJob(nativeJobId) }
            }
            runCatching { scopeToPause?.activeOrtHolder?.getAndSet(null)?.requestTerminate() }
            val currentBanner = _bannerState.value
            if (currentBanner != null) {
                _bannerState.value = currentBanner.copy(isPaused = true)
                _jobEvents.tryEmit(SeparationJobEvent.Paused(currentBanner.title, PauseReason.TIMEOUT))
            }
        } finally {
            releaseWakeLock()
            stopForegroundCompat(removeNotification = false)
            stopSelf(startId)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val isMemoryPressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        if (isMemoryPressure) {
            activeSessionScope?.markPaused(PauseReason.USER_PAUSE)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        activeSessionScope?.markPaused(PauseReason.USER_PAUSE)
    }

    fun updateProgressNotification(completedChunks: Int, totalChunks: Int, title: String? = null) {
        if (totalChunks <= 0) return
        val compat = cachedNotificationCompat ?: NotificationManagerCompat.from(this)
        if (!compat.areNotificationsEnabled()) return
        val percent = ((completedChunks.toLong() * 100L) / totalChunks.toLong()).toInt().coerceIn(0, 100)
        val nowMs = SystemClock.elapsedRealtime()
        if (percent == lastNotifiedPercent && percent < 100) return
        if (percent != 0 && percent != 100 && (nowMs - lastNotifyElapsedMs) < NOTIFY_MIN_INTERVAL_MS) return
        lastNotifiedPercent = percent
        lastNotifyElapsedMs = nowMs
        val manager = cachedNotificationManager
            ?: (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
            ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(percent, title))
    }

    private fun updateStatusNotification(contentText: String, progressPercent: Int?) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.separation_notification_title))
            .setContentText(contentText)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        }
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    fun finishService(startId: Int? = null) {
        releaseWakeLock()
        stopForegroundCompat()
        if (startId != null) {
            stopSelf(startId)
        } else {
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        synchronized(wakeLockGuard) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = partialWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKE_LOCK_TAG,
            ).apply {
                setReferenceCounted(false)
                partialWakeLock = this
            }
            if (!wl.isHeld) {
                wl.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) {
            val wl = partialWakeLock ?: return
            if (wl.isHeld) {
                runCatching { wl.release() }
            }
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean = true) {
        val behavior = if (removeNotification) {
            ServiceCompat.STOP_FOREGROUND_REMOVE
        } else {
            ServiceCompat.STOP_FOREGROUND_DETACH
        }
        ServiceCompat.stopForeground(this, behavior)
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.separation_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.separation_notification_channel_description)
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(progressPercent: Int?, title: String?): Notification {
        val contentText = when {
            progressPercent != null && !title.isNullOrBlank() ->
                getString(R.string.separation_notification_progress_with_title, title, progressPercent)
            progressPercent != null ->
                getString(R.string.separation_notification_progress, progressPercent)
            else ->
                getString(R.string.separation_notification_preparing)
        }
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.separation_notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (progressPercent != null) {
            builder.setProgress(100, progressPercent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun toUiThermalLevel(level: ThermalLevel): UiThermalLevel = when (level) {
        ThermalLevel.NORMAL -> UiThermalLevel.NORMAL
        ThermalLevel.LIGHT -> UiThermalLevel.LIGHT
        ThermalLevel.MODERATE -> UiThermalLevel.MODERATE
        ThermalLevel.SEVERE -> UiThermalLevel.SEVERE
    }

    companion object {
        private const val TAG = "SeparationFGS"
        const val NOTIFICATION_CHANNEL_ID = "miswolf_separation"
        const val NOTIFICATION_ID = 4101
        const val ACTION_START = "com.miswolf.app.separation.ACTION_START"
        const val ACTION_STOP = "com.miswolf.app.separation.ACTION_STOP"
        private const val WAKE_LOCK_TAG = "miswolf:separation_wakelock"
        private const val WAKE_LOCK_TIMEOUT_MS = 20L * 60L * 1000L
        private const val MAX_INPUT_AUDIO_BYTES = 512L * 1024L * 1024L
        private const val NOTIFY_MIN_INTERVAL_MS = 500L

        fun resolveForegroundServiceType(): Int {
            return if (Build.VERSION.SDK_INT >= 35) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        }

        fun createStartIntent(context: Context): Intent {
            return Intent(context, SeparationForegroundService::class.java).apply {
                action = ACTION_START
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, SeparationForegroundService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }
}
