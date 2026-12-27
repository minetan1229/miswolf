package com.miswolf.app

import android.app.Application
import android.content.Context
import com.miswolf.app.diagnosis.DiagnosisAnalysisPipeline
import com.miswolf.app.diagnosis.PendingTakeAnalysisStore
import com.miswolf.app.diagnosis.TakeAnalysisUseCase
import com.miswolf.app.diagnostics.DiagnosticRingLogger
import com.miswolf.app.nativebridge.AudioEngineGateway
import com.miswolf.app.nativebridge.NativeAudioEngineGateway
import com.miswolf.app.storage.ActiveTakeLeaseManager
import com.miswolf.app.storage.CacheMaintenanceController
import com.miswolf.app.storage.CalibrationProfileStore
import com.miswolf.app.storage.JsonFileCalibrationProfileStore
import com.miswolf.app.storage.JsonFileAppPreferencesStore
import com.miswolf.app.storage.JsonFileLruIndexStore
import com.miswolf.app.storage.MiswolfStorageLayout
import com.miswolf.app.storage.StorageLruManager
import com.miswolf.app.storage.TakeSummaryRepository
import com.miswolf.app.ui.state.ActiveTakeLeaseRegistry
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch

/**
 * Process-wide dependency container guaranteeing a single shared [ActiveTakeLeaseManager],
 * [StorageLruManager], [TakeSummaryRepository], and FIFO native control dispatcher.
 */
class MiswolfAppContainer(
    val appContext: Context,
) {
    val storageLayout: MiswolfStorageLayout = MiswolfStorageLayout(appContext.filesDir)
    val leaseManager: ActiveTakeLeaseManager = ActiveTakeLeaseManager(storageLayout)
    val leaseRegistry: ActiveTakeLeaseRegistry = ActiveTakeLeaseRegistry(leaseManager)
    val lruStore: JsonFileLruIndexStore = JsonFileLruIndexStore(
        File(storageLayout.rootDir, LRU_INDEX_FILE_NAME),
        allowedRootDir = storageLayout.rootDir,
    )
    val lruManager: StorageLruManager = StorageLruManager(
        leaseManager = leaseManager,
        indexStore = lruStore,
    )
    val prefsStore: JsonFileAppPreferencesStore by lazy {
        JsonFileAppPreferencesStore(File(storageLayout.rootDir, PREFS_FILE_NAME))
    }
    val calibrationProfileStore: CalibrationProfileStore by lazy {
        JsonFileCalibrationProfileStore(File(storageLayout.rootDir, CALIBRATION_PROFILES_FILE_NAME))
    }
    val cacheMaintenance: CacheMaintenanceController by lazy {
        CacheMaintenanceController(
            layout = storageLayout,
            leaseManager = leaseManager,
            lruManager = lruManager,
            prefsStore = prefsStore,
        )
    }
    val takeSummaryRepository: TakeSummaryRepository by lazy {
        TakeSummaryRepository(
            layout = storageLayout,
            lruManager = lruManager,
        )
    }
    val audioGateway: AudioEngineGateway by lazy { NativeAudioEngineGateway() }
    val analysisPipeline: DiagnosisAnalysisPipeline by lazy { DiagnosisAnalysisPipeline() }
    val pendingTakeAnalysisStore: PendingTakeAnalysisStore = PendingTakeAnalysisStore()
    val takeAnalysisUseCase: TakeAnalysisUseCase by lazy {
        TakeAnalysisUseCase(
            gateway = audioGateway,
            layout = storageLayout,
            pipeline = analysisPipeline,
            summaryRepository = takeSummaryRepository,
            pendingStore = pendingTakeAnalysisStore,
            logger = DiagnosticRingLogger.shared,
        )
    }

    // Dedicated single-threaded FIFO lane for lightweight native control calls (never blocks UI or heavy IO).
    val audioControlDispatcher: CloseableCoroutineDispatcher by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "miswolf-audio-ctrl").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }

    // App-lifetime scope used for NonCancellable native handle teardown from ViewModel.onCleared().
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Defer orphan cleanup and LRU index warm-up off the main thread during cold start.
        appScope.launch(Dispatchers.IO) {
            runCatching {
                leaseManager.recoverOrphans(
                    activeJobIds = emptySet(),
                    nowUtcMs = System.currentTimeMillis(),
                )
            }
            runCatching { lruManager.totalBytes() }
        }
    }

    companion object {
        private const val PREFS_FILE_NAME = "app_preferences.json"
        private const val LRU_INDEX_FILE_NAME = "lru_index.json"
        private const val CALIBRATION_PROFILES_FILE_NAME = "calibration_profiles.json"

        @Volatile
        private var fallbackContainer: MiswolfAppContainer? = null

        fun from(context: Context): MiswolfAppContainer {
            val app = context.applicationContext
            if (app is MiswolfApplication) {
                return app.container
            }
            return fallbackContainer ?: synchronized(this) {
                fallbackContainer ?: MiswolfAppContainer(app).also { fallbackContainer = it }
            }
        }
    }
}

class MiswolfApplication : Application() {
    lateinit var container: MiswolfAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = MiswolfAppContainer(applicationContext)
    }

    companion object {
        fun containerFrom(context: Context): MiswolfAppContainer = MiswolfAppContainer.from(context)
    }
}
