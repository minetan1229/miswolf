package com.miswolf.app.ui.navigation

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.miswolf.app.MiswolfApplication
import com.miswolf.app.audio.AudioSessionSystemObserver
import com.miswolf.app.ui.components.RecordAudioPermissionDialog
import com.miswolf.app.ui.components.openAppPermissionSettings
import com.miswolf.app.ui.screens.CalibrationModal
import com.miswolf.app.ui.state.CalibrationUiEvent
import com.miswolf.app.ui.screens.DiagnosisScreen
import com.miswolf.app.ui.screens.GrowthScreen
import com.miswolf.app.ui.screens.HomeScreen
import com.miswolf.app.ui.screens.KaraokeScreen
import com.miswolf.app.ui.screens.SettingsSheet
import com.miswolf.app.ui.screens.SingScreen
import com.miswolf.app.ui.state.DiagnosisUiEvent
import com.miswolf.app.ui.state.HomeUiEvent
import com.miswolf.app.ui.state.KaraokeUiEvent
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.SeparationMiniBarAction
import com.miswolf.app.ui.state.SingUiEvent
import com.miswolf.app.ui.state.UiEffect
import com.miswolf.app.ui.viewmodel.CalibrationViewModel
import com.miswolf.app.ui.viewmodel.DiagnosisViewModel
import com.miswolf.app.ui.viewmodel.GrowthViewModel
import com.miswolf.app.ui.viewmodel.HomeViewModel
import com.miswolf.app.ui.viewmodel.KaraokeViewModel
import com.miswolf.app.ui.viewmodel.SettingsViewModel
import com.miswolf.app.ui.viewmodel.SingViewModel
import com.miswolf.app.update.AppUpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Navigates between top-level bottom-bar tabs preserving state per DD-6 §2.
 */
fun NavHostController.navigateToTopLevelTab(route: Any) {
    navigate(route) {
        popUpTo<HomeRoute> {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
fun MiswolfNavHost(
    navController: NavHostController,
    modifier: Modifier = Modifier,
    showCalibrationModal: Boolean = false,
    onOpenCalibration: () -> Unit = {},
    onDismissCalibration: () -> Unit = {},
    showSettingsSheet: Boolean = false,
    onOpenSettings: () -> Unit = {},
    onDismissSettings: () -> Unit = {},
    onSeparationBannerChange: (SeparationBannerState?) -> Unit = {},
    onRegisterMiniBarActionHandler: (((SeparationMiniBarAction) -> Unit)?) -> Unit = {},
    onShowMessage: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val storageLayout = remember(appContext) { MiswolfApplication.containerFrom(appContext).storageLayout }
    val homeFactory = remember(appContext) { HomeViewModel.factory(appContext) }
    val karaokeFactory = remember(appContext) { KaraokeViewModel.factory(appContext) }
    val growthFactory = remember(appContext) { GrowthViewModel.factory(appContext) }
    val settingsFactory = remember(appContext) { SettingsViewModel.factory(appContext) }
    val singFactory = remember(appContext) { SingViewModel.factory(appContext) }
    val diagnosisFactory = remember(appContext) { DiagnosisViewModel.factory(appContext) }
    val calibrationFactory = remember(appContext) { CalibrationViewModel.factory(appContext) }

    NavHost(
        navController = navController,
        startDestination = HomeRoute,
        modifier = modifier,
    ) {
        composable<HomeRoute> {
            val homeViewModel: HomeViewModel = viewModel(factory = homeFactory)
            val state by homeViewModel.uiState.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current

            LaunchedEffect(lifecycleOwner, homeViewModel) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    homeViewModel.loadLatestSummary()
                }
            }

            CollectUiEffects(
                effects = homeViewModel.effects,
                navController = navController,
                onShowMessage = onShowMessage,
            )

            HomeScreen(
                state = state,
                onEvent = { event ->
                    when (event) {
                        HomeUiEvent.ClickOpenCalibration -> onOpenCalibration()
                        HomeUiEvent.ClickOpenSettings -> onOpenSettings()
                        HomeUiEvent.ClickOpenKaraokeTab -> navController.navigateToTopLevelTab(KaraokeRoute)
                        else -> homeViewModel.onEvent(event)
                    }
                },
            )
        }

        composable<KaraokeRoute> {
            val karaokeViewModel: KaraokeViewModel = viewModel(factory = karaokeFactory)
            val state by karaokeViewModel.uiState.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current
            var hasAskedNotificationPerm by rememberSaveable { mutableStateOf(false) }

            LaunchedEffect(lifecycleOwner, karaokeViewModel) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    karaokeViewModel.refreshLibrary()
                }
            }

            LaunchedEffect(karaokeViewModel) {
                onRegisterMiniBarActionHandler { action ->
                    val nextBanner = karaokeViewModel.handleMiniBarAction(action)
                    onSeparationBannerChange(nextBanner)
                }
            }

            val safPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri != null) {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                    karaokeViewModel.onEvent(KaraokeUiEvent.OnSafUriSelected(uri.toString()))
                }
            }

            val launchAudioPickerSafely: () -> Unit = {
                runCatching {
                    safPickerLauncher.launch(arrayOf("audio/*"))
                }.onFailure {
                    onShowMessage("ファイル選択アプリが見つかりません")
                }
            }

            val notificationPermLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
            ) { _ ->
                // Non-blocking: proceed to audio picker whether notification permission is granted or denied.
                launchAudioPickerSafely()
            }

            val manifestPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri != null) {
                    karaokeViewModel.onEvent(KaraokeUiEvent.OnModelManifestSelected(uri.toString()))
                }
            }

            val onnxPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri != null) {
                    karaokeViewModel.onEvent(KaraokeUiEvent.OnModelOnnxSelected(uri.toString()))
                }
            }

            LaunchedEffect(state.separationBanner) {
                onSeparationBannerChange(state.separationBanner)
            }

            CollectUiEffects(
                effects = karaokeViewModel.effects,
                navController = navController,
                onShowMessage = onShowMessage,
                onLaunchSafAudioPicker = {
                    val needsNotificationPrompt = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !hasAskedNotificationPerm &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) != PackageManager.PERMISSION_GRANTED
                    if (needsNotificationPrompt) {
                        hasAskedNotificationPerm = true
                        notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        launchAudioPickerSafely()
                    }
                },
                onLaunchSafModelManifestPicker = {
                    runCatching {
                        manifestPickerLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                    }.onFailure {
                        onShowMessage("ファイル選択アプリが見つかりません")
                    }
                },
                onLaunchSafModelOnnxPicker = {
                    runCatching {
                        onnxPickerLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                    }.onFailure {
                        onShowMessage("ファイル選択アプリが見つかりません")
                    }
                },
            )

            KaraokeScreen(
                state = state,
                onEvent = karaokeViewModel::onEvent,
                onOpenSettings = onOpenSettings,
                coverFileProvider = { songId ->
                    runCatching { storageLayout.songCoverFile(songId) }.getOrNull()
                },
            )
        }

        composable<GrowthRoute> {
            val growthViewModel: GrowthViewModel = viewModel(factory = growthFactory)
            val state by growthViewModel.uiState.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current

            LaunchedEffect(lifecycleOwner, growthViewModel) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    growthViewModel.refreshHistory()
                }
            }

            CollectUiEffects(
                effects = growthViewModel.effects,
                navController = navController,
                onShowMessage = onShowMessage,
            )

            GrowthScreen(
                state = state,
                onEvent = growthViewModel::onEvent,
            )
        }

        composable<SingRoute> {
            val singViewModel: SingViewModel = viewModel(factory = singFactory)
            val state by singViewModel.uiState.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current

            LaunchedEffect(lifecycleOwner) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    singViewModel.setUiStarted(true)
                    try {
                        awaitCancellation()
                    } finally {
                        singViewModel.setUiStarted(false)
                    }
                }
            }

            // Lifecycle boundary separation: stop SOLO/KARAOKE recording on true background ON_STOP
            // (preserving active recording and audio focus across configuration changes such as rotation).
            val audioObserver = remember(appContext, singViewModel) {
                AudioSessionSystemObserver(
                    context = appContext,
                    onFocusLost = { transient ->
                        val msg = if (transient) {
                            "他アプリの音声割り込みにより録音を停止しました"
                        } else {
                            "オーディオフォーカス喪失のため録音を停止しました"
                        }
                        singViewModel.stopRecordingOnBackgroundOrInterrupt(msg)
                    },
                    onBecomingNoisy = {
                        singViewModel.stopRecordingOnBackgroundOrInterrupt("音声出力が切断されたため録音を停止しました")
                    },
                    onRouteChanged = { snap ->
                        singViewModel.onAudioRouteChanged(snap)
                    },
                    focusRequest = singViewModel.sharedAudioFocusRequest,
                )
            }

            DisposableEffect(lifecycleOwner, audioObserver, singViewModel) {
                singViewModel.bindAudioFocusHandlers(
                    requester = { exclusive -> audioObserver.requestAudioFocus(exclusive) },
                    abandoner = { audioObserver.abandonAudioFocus() },
                )
                audioObserver.startObserving()
                val stopObserver = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) {
                        val isConfigChange = context.findActivity()?.isChangingConfigurations == true
                        if (!isConfigChange && singViewModel.uiState.value.isRecording) {
                            singViewModel.stopRecordingOnBackgroundOrInterrupt("バックグラウンド移行のため録音を停止しました")
                        }
                    }
                }
                lifecycleOwner.lifecycle.addObserver(stopObserver)
                onDispose {
                    val isConfigChange = context.findActivity()?.isChangingConfigurations == true
                    lifecycleOwner.lifecycle.removeObserver(stopObserver)
                    singViewModel.clearAudioFocusHandlers()
                    audioObserver.stopObserving(abandonFocus = !isConfigChange)
                }
            }

            var showDiscardRecordingDialog by remember { mutableStateOf(false) }

            CollectUiEffects(
                effects = singViewModel.effects,
                navController = navController,
                onShowMessage = onShowMessage,
                onNavigateRoute = { route ->
                    if (route is DiagnosisRoute) {
                        navController.navigate(route) {
                            popUpTo<SingRoute> { inclusive = true }
                            launchSingleTop = true
                        }
                    } else {
                        navController.navigate(route) {
                            launchSingleTop = true
                        }
                    }
                },
                onShowDiscardRecordingDialog = { showDiscardRecordingDialog = true },
            )

            val lrcPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri != null) {
                    singViewModel.loadLrcFromUri(context, uri)
                }
            }

            var showMicRationaleDialog by remember { mutableStateOf(false) }
            var micPermanentlyDenied by remember { mutableStateOf(false) }
            var hasRequestedMicOnce by rememberSaveable { mutableStateOf(false) }

            val micPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
            ) { granted ->
                if (granted) {
                    showMicRationaleDialog = false
                    micPermanentlyDenied = false
                    singViewModel.onEvent(SingUiEvent.ToggleRecording)
                } else {
                    val activity = context.findActivity()
                    val shouldShowRationale = activity != null &&
                        ActivityCompat.shouldShowRequestPermissionRationale(
                            activity,
                            Manifest.permission.RECORD_AUDIO,
                        )
                    micPermanentlyDenied = hasRequestedMicOnce && !shouldShowRationale
                    showMicRationaleDialog = true
                }
            }

            if (showMicRationaleDialog) {
                RecordAudioPermissionDialog(
                    permanentlyDenied = micPermanentlyDenied,
                    onRequestAgain = {
                        showMicRationaleDialog = false
                        hasRequestedMicOnce = true
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onOpenAppSettings = {
                        showMicRationaleDialog = false
                        openAppPermissionSettings(context)
                    },
                    onDismiss = { showMicRationaleDialog = false },
                )
            }

            SingScreen(
                state = state,
                frameState = singViewModel.frameState,
                onEvent = { event ->
                    if (event == SingUiEvent.ToggleRecording && !state.isRecording) {
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            singViewModel.onEvent(event)
                        } else {
                            val activity = context.findActivity()
                            val showRationale = activity != null &&
                                ActivityCompat.shouldShowRequestPermissionRationale(
                                    activity,
                                    Manifest.permission.RECORD_AUDIO,
                                )
                            if (showRationale) {
                                micPermanentlyDenied = false
                                showMicRationaleDialog = true
                            } else {
                                hasRequestedMicOnce = true
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    } else {
                        singViewModel.onEvent(event)
                    }
                },
                onPollFrame = singViewModel::pollRealtimeFrame,
                onPickLrcFile = {
                    runCatching {
                        lrcPickerLauncher.launch(arrayOf("text/*", "*/*"))
                    }.onFailure {
                        onShowMessage("歌詞ファイル選択アプリが見つかりません")
                    }
                },
                showDiscardDialog = showDiscardRecordingDialog,
                onDismissDiscardDialog = { showDiscardRecordingDialog = false },
            )
        }

        composable<DiagnosisRoute> {
            val diagnosisViewModel: DiagnosisViewModel = viewModel(factory = diagnosisFactory)
            val state by diagnosisViewModel.uiState.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current
            val audioObserver = remember(context, diagnosisViewModel) {
                AudioSessionSystemObserver(
                    context = context,
                    onFocusLost = {
                        diagnosisViewModel.stopPlaybackOnInterrupt("他のアプリが音声を使用したため再生を停止しました")
                    },
                    onBecomingNoisy = {
                        diagnosisViewModel.stopPlaybackOnInterrupt("音声出力が切断されたため再生を停止しました")
                    },
                    onRouteChanged = {},
                    focusRequest = diagnosisViewModel.sharedAudioFocusRequest,
                )
            }

            DisposableEffect(lifecycleOwner, audioObserver, diagnosisViewModel) {
                diagnosisViewModel.bindAudioFocusHandlers(
                    requester = { exclusive -> audioObserver.requestAudioFocus(exclusive) },
                    abandoner = { audioObserver.abandonAudioFocus() },
                )
                audioObserver.startObserving()
                val stopObserver = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) {
                        val isConfigChange = context.findActivity()?.isChangingConfigurations == true
                        if (!isConfigChange) {
                            diagnosisViewModel.stopPlaybackOnInterrupt("バックグラウンド移行のため再生を停止しました")
                        }
                    }
                }
                lifecycleOwner.lifecycle.addObserver(stopObserver)
                onDispose {
                    val isConfigChange = context.findActivity()?.isChangingConfigurations == true
                    lifecycleOwner.lifecycle.removeObserver(stopObserver)
                    diagnosisViewModel.clearAudioFocusHandlers()
                    audioObserver.stopObserving(abandonFocus = !isConfigChange)
                }
            }

            LaunchedEffect(lifecycleOwner) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    diagnosisViewModel.setUiStarted(true)
                    try {
                        awaitCancellation()
                    } finally {
                        diagnosisViewModel.setUiStarted(false)
                    }
                }
            }

            CollectUiEffects(
                effects = diagnosisViewModel.effects,
                navController = navController,
                onShowMessage = onShowMessage,
                onNavigateRoute = { route ->
                    if (route is SingRoute) {
                        navController.navigate(route) {
                            popUpTo<DiagnosisRoute> { inclusive = true }
                            launchSingleTop = true
                        }
                    } else {
                        navController.navigate(route) {
                            launchSingleTop = true
                        }
                    }
                },
            )

            DiagnosisScreen(
                state = state,
                waveformHolder = diagnosisViewModel.waveformHolder,
                onEvent = { event ->
                    if (event is DiagnosisUiEvent.ClickOpenCalibration) {
                        onOpenCalibration()
                    } else {
                        diagnosisViewModel.onEvent(event)
                    }
                },
            )
        }
    }

    if (showCalibrationModal) {
        val calibrationViewModel: CalibrationViewModel = viewModel(factory = calibrationFactory)
        val calibrationState by calibrationViewModel.uiState.collectAsStateWithLifecycle()
        var pendingCalibrationEvent by remember { mutableStateOf<CalibrationUiEvent.StartPhase?>(null) }
        var showCalMicDialog by remember { mutableStateOf(false) }
        var calMicPermanentlyDenied by remember { mutableStateOf(false) }
        var calHasRequestedMicOnce by rememberSaveable { mutableStateOf(false) }

        val calMicLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            val pending = pendingCalibrationEvent
            pendingCalibrationEvent = null
            if (granted && pending != null) {
                showCalMicDialog = false
                calMicPermanentlyDenied = false
                calibrationViewModel.onEvent(pending)
            } else if (!granted) {
                val activity = context.findActivity()
                val shouldShow = activity != null &&
                    ActivityCompat.shouldShowRequestPermissionRationale(
                        activity,
                        Manifest.permission.RECORD_AUDIO,
                    )
                calMicPermanentlyDenied = calHasRequestedMicOnce && !shouldShow
                showCalMicDialog = true
            }
        }

        if (showCalMicDialog) {
            RecordAudioPermissionDialog(
                permanentlyDenied = calMicPermanentlyDenied,
                onRequestAgain = {
                    showCalMicDialog = false
                    calHasRequestedMicOnce = true
                    calMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
                onOpenAppSettings = {
                    showCalMicDialog = false
                    openAppPermissionSettings(context)
                },
                onDismiss = {
                    showCalMicDialog = false
                    pendingCalibrationEvent = null
                },
            )
        }

        CollectUiEffects(
            effects = calibrationViewModel.effects,
            navController = navController,
            onShowMessage = onShowMessage,
            onNavigateBack = onDismissCalibration,
        )

        CalibrationModal(
            state = calibrationState,
            onEvent = { event ->
                if (event is CalibrationUiEvent.StartPhase) {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        calibrationViewModel.onEvent(event)
                    } else {
                        pendingCalibrationEvent = event
                        val activity = context.findActivity()
                        val showRationale = activity != null &&
                            ActivityCompat.shouldShowRequestPermissionRationale(
                                activity,
                                Manifest.permission.RECORD_AUDIO,
                            )
                        if (showRationale) {
                            calMicPermanentlyDenied = false
                            showCalMicDialog = true
                        } else {
                            calHasRequestedMicOnce = true
                            calMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                } else {
                    calibrationViewModel.onEvent(event)
                }
            },
            onDismiss = onDismissCalibration,
        )
    }

    if (showSettingsSheet) {
        val settingsViewModel: SettingsViewModel = viewModel(factory = settingsFactory)
        val settingsState by settingsViewModel.uiState.collectAsStateWithLifecycle()
        val updateCoordinator = remember(appContext) {
            MiswolfApplication.containerFrom(appContext).updateCoordinator
        }
        val updateState by updateCoordinator.state.collectAsStateWithLifecycle()

        LaunchedEffect(Unit) {
            settingsViewModel.refreshUsage()
        }

        CollectUiEffects(
            effects = settingsViewModel.effects,
            navController = navController,
            onShowMessage = onShowMessage,
            onNavigateBack = onDismissSettings,
        )

        if (!updateState.isForceBlocking) {
            SettingsSheet(
                state = settingsState,
                onEvent = settingsViewModel::onEvent,
                onDismiss = onDismissSettings,
                currentVersionName = updateCoordinator.currentVersionName,
                updateState = updateState,
                onCheckForUpdates = updateCoordinator::checkManually,
                onStartUpdate = updateCoordinator::startUpdate,
                onDismissUpdate = updateCoordinator::dismissOptionalUpdate,
                onOpenInstallPermissionSettings = {
                    runCatching {
                        val intent = updateCoordinator.createInstallPermissionIntent()
                        if (context !is Activity) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }.onFailure {
                        onShowMessage("インストール許可設定画面を開けませんでした。")
                    }
                },
                onConfirmPendingInstall = {
                    val confirmIntent = updateCoordinator.peekPendingConfirmIntent()
                    if (confirmIntent != null) {
                        runCatching {
                            val launchIntent = Intent(confirmIntent).apply {
                                if (context !is Activity) {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            }
                            context.startActivity(launchIntent)
                        }.onFailure {
                            onShowMessage("インストール確認画面を開けませんでした。")
                        }
                    } else {
                        val current = updateState
                        if (current is AppUpdateState.AwaitingUserConfirmation) {
                            updateCoordinator.startUpdate(current.candidate)
                        } else {
                            onShowMessage("確認画面を再取得できませんでした。もう一度更新をお試しください。")
                        }
                    }
                },
                onOpenManualDownload = { url ->
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                            if (context !is Activity) {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        }
                        context.startActivity(intent)
                    }.onFailure {
                        onShowMessage("GitHub Releases を開けませんでした。")
                    }
                },
            )
        }
    }
}

@Composable
private fun CollectUiEffects(
    effects: Flow<UiEffect>,
    navController: NavHostController,
    onShowMessage: (String) -> Unit,
    onNavigateRoute: ((Any) -> Unit)? = null,
    onNavigateBack: (() -> Unit)? = null,
    onLaunchSafAudioPicker: (() -> Unit)? = null,
    onLaunchSafModelManifestPicker: (() -> Unit)? = null,
    onLaunchSafModelOnnxPicker: (() -> Unit)? = null,
    onShowDiscardRecordingDialog: (() -> Unit)? = null,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(effects, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(Dispatchers.Main.immediate) {
                effects.collect { effect ->
                    when (effect) {
                        is UiEffect.NavigateTo -> {
                            if (onNavigateRoute != null) {
                                onNavigateRoute(effect.route)
                            } else {
                                navController.navigate(effect.route) {
                                    launchSingleTop = true
                                }
                            }
                        }

                        UiEffect.NavigateBack -> {
                            if (onNavigateBack != null) {
                                onNavigateBack()
                            } else {
                                navController.popBackStack()
                            }
                        }

                        is UiEffect.ShowSnackbar -> onShowMessage(effect.message)
                        UiEffect.LaunchSafAudioPicker -> onLaunchSafAudioPicker?.invoke()
                        UiEffect.LaunchSafModelManifestPicker -> onLaunchSafModelManifestPicker?.invoke()
                        UiEffect.LaunchSafModelOnnxPicker -> onLaunchSafModelOnnxPicker?.invoke()
                        UiEffect.ShowDiscardRecordingDialog -> onShowDiscardRecordingDialog?.invoke()
                    }
                }
            }
        }
    }
}


private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
