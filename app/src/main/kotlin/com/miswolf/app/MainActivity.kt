package com.miswolf.app

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.miswolf.app.ui.components.CoverArtCache
import com.miswolf.app.ui.components.ForceUpdateOverlay
import com.miswolf.app.ui.components.MiswolfBottomBar
import com.miswolf.app.ui.components.SeparationMiniBar
import com.miswolf.app.ui.components.StartupPitchStaircaseOverlay
import com.miswolf.app.ui.components.shouldSkipStartupAnimation
import com.miswolf.app.ui.navigation.GrowthRoute
import com.miswolf.app.ui.navigation.HomeRoute
import com.miswolf.app.ui.navigation.KaraokeRoute
import com.miswolf.app.ui.navigation.MiswolfNavHost
import com.miswolf.app.ui.navigation.navigateToTopLevelTab
import com.miswolf.app.ui.state.SeparationBannerState
import com.miswolf.app.ui.state.SeparationMiniBarAction
import com.miswolf.app.ui.state.ThermalLevel
import com.miswolf.app.ui.theme.MiswolfTheme
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.app.update.AppUpdateCoordinator
import com.miswolf.app.update.AppUpdateState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        val shouldPlayStartup = savedInstanceState == null &&
            !shouldSkipStartupAnimation(this) &&
            MiswolfApplication.containerFrom(this).tryConsumeStartupAnimation()
        if (shouldPlayStartup) {
            // Hand off directly to the matching white-canvas Compose overlay without double-fading.
            splashScreen.setOnExitAnimationListener { splashScreenViewProvider ->
                splashScreenViewProvider.remove()
            }
        }
        setContent {
            MiswolfTheme {
                MiswolfRootApp(initialPlayStartupAnimation = shouldPlayStartup)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            CoverArtCache.evictAll()
        }
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        CoverArtCache.evictAll()
    }
}

@Composable
private fun MiswolfRootApp(
    initialPlayStartupAnimation: Boolean = false,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val updateCoordinator = remember(appContext) {
        MiswolfApplication.containerFrom(appContext).updateCoordinator
    }
    val isForceBlockingFlow = remember(updateCoordinator) {
        updateCoordinator.state.map { it.isForceBlocking }.distinctUntilChanged()
    }
    val isForceBlocking by isForceBlockingFlow.collectAsStateWithLifecycle(initialValue = false)

    LaunchedEffect(updateCoordinator) {
        // Yield the first frame before issuing startup network check so cold start stays smooth.
        withFrameNanos { }
        updateCoordinator.checkOnStartupOnce()
    }

    DisposableEffect(lifecycleOwner, updateCoordinator) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                updateCoordinator.onHostResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showStartupOverlay by remember { mutableStateOf(initialPlayStartupAnimation) }
    var showCalibrationModal by rememberSaveable { mutableStateOf(false) }
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
    var separationBanner by remember { mutableStateOf<SeparationBannerState?>(null) }
    var miniBarActionHandler by remember { mutableStateOf<((SeparationMiniBarAction) -> Unit)?>(null) }

    // Consume the startup overlay permanently if navigation leaves Home before completion.
    LaunchedEffect(currentDestination) {
        if (currentDestination != null && !currentDestination.hasRoute<HomeRoute>()) {
            showStartupOverlay = false
        }
    }

    LaunchedEffect(isForceBlocking) {
        if (isForceBlocking) {
            showStartupOverlay = false
            showSettingsSheet = false
            showCalibrationModal = false
        }
    }

    val currentTab = when {
        currentDestination?.hasRoute<HomeRoute>() == true -> 0
        currentDestination?.hasRoute<KaraokeRoute>() == true -> 1
        currentDestination?.hasRoute<GrowthRoute>() == true -> 2
        else -> -1
    }
    val showBottomBar = currentTab >= 0
    val isStartupOverlayVisible = showStartupOverlay &&
        !isForceBlocking &&
        (currentDestination == null || currentDestination.hasRoute<HomeRoute>())

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .background(MiswolfTokens.colors.canvas)
                .then(
                    if (isForceBlocking || isStartupOverlayVisible) {
                        Modifier.clearAndSetSemantics { }
                    } else {
                        Modifier
                    },
                ),
            containerColor = MiswolfTokens.colors.canvas,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = {
                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = if (!showBottomBar) {
                        Modifier
                            .navigationBarsPadding()
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    } else {
                        Modifier
                    },
                )
            },
            bottomBar = {
                if (showBottomBar) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        val activeBanner = separationBanner
                        if (activeBanner != null) {
                            SeparationMiniBar(
                                banner = activeBanner,
                                onAction = { action ->
                                    val handler = miniBarActionHandler
                                    if (handler != null) {
                                        handler(action)
                                    } else {
                                        val isThermalBlocked = activeBanner.isThermalWaiting ||
                                            activeBanner.thermalLevel == ThermalLevel.MODERATE ||
                                            activeBanner.thermalLevel == ThermalLevel.SEVERE
                                        if (action == SeparationMiniBarAction.RESUME && isThermalBlocked) {
                                            scope.launch {
                                                snackbarHostState.showSnackbar("端末の温度が下がるまで再開できません。")
                                            }
                                        } else {
                                            separationBanner = when (action) {
                                                SeparationMiniBarAction.PAUSE -> activeBanner.copy(isPaused = true)
                                                SeparationMiniBarAction.RESUME -> activeBanner.copy(isPaused = false)
                                                SeparationMiniBarAction.CANCEL -> null
                                            }
                                        }
                                    }
                                },
                            )
                        }
                        MiswolfBottomBar(
                            currentTab = currentTab,
                            onSelectTab = { index ->
                                val route: Any = when (index) {
                                    0 -> HomeRoute
                                    1 -> KaraokeRoute
                                    else -> GrowthRoute
                                }
                                navController.navigateToTopLevelTab(route)
                            },
                        )
                    }
                }
            },
        ) { innerPadding ->
            MiswolfNavHost(
                navController = navController,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                showCalibrationModal = showCalibrationModal && !isForceBlocking,
                onOpenCalibration = { showCalibrationModal = true },
                onDismissCalibration = { showCalibrationModal = false },
                showSettingsSheet = showSettingsSheet && !isForceBlocking,
                onOpenSettings = { showSettingsSheet = true },
                onDismissSettings = { showSettingsSheet = false },
                onSeparationBannerChange = { banner -> separationBanner = banner },
                onRegisterMiniBarActionHandler = { handler -> miniBarActionHandler = handler },
                onShowMessage = { message ->
                    scope.launch { snackbarHostState.showSnackbar(message) }
                },
            )
        }

        if (isStartupOverlayVisible) {
            StartupPitchStaircaseOverlay(
                onFinished = { showStartupOverlay = false },
            )
        }

        UpdateOverlayHost(
            updateCoordinator = updateCoordinator,
            onShowMessage = { message ->
                scope.launch { snackbarHostState.showSnackbar(message) }
            },
        )
    }
}

@Composable
private fun UpdateOverlayHost(
    updateCoordinator: AppUpdateCoordinator,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val updateState by updateCoordinator.state.collectAsStateWithLifecycle()
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val launchIntentSafely: (Intent, String) -> Unit = { intent, errorMsg ->
        runCatching {
            val launchIntent = Intent(intent).apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(launchIntent)
        }.onFailure {
            onShowMessage(errorMsg)
        }
    }

    val isAwaitingConfirm = updateState is AppUpdateState.AwaitingUserConfirmation
    LaunchedEffect(isAwaitingConfirm, isResumed) {
        if (isAwaitingConfirm && isResumed) {
            val confirmIntent = updateCoordinator.takeAutoLaunchConfirmIntent()
            if (confirmIntent != null) {
                launchIntentSafely(confirmIntent, "インストール確認画面を開けませんでした。")
            }
        }
    }

    val deferredAudioMessage = (updateState as? AppUpdateState.Error)
        ?.takeIf { !it.isForce && it.retryCandidate?.isForceUpdate == true }
        ?.message
    LaunchedEffect(deferredAudioMessage) {
        if (deferredAudioMessage != null) {
            onShowMessage(deferredAudioMessage)
        }
    }

    if (updateState.isForceBlocking) {
        ForceUpdateOverlay(
            state = updateState,
            onOpenInstallPermissionSettings = {
                launchIntentSafely(
                    updateCoordinator.createInstallPermissionIntent(),
                    "インストール許可設定画面を開けませんでした。",
                )
            },
            onConfirmPendingInstall = {
                val confirmIntent = updateCoordinator.peekPendingConfirmIntent()
                if (confirmIntent != null) {
                    launchIntentSafely(confirmIntent, "インストール確認画面を開けませんでした。")
                } else {
                    val state = updateState
                    if (state is AppUpdateState.AwaitingUserConfirmation) {
                        updateCoordinator.startUpdate(state.candidate)
                    }
                }
            },
            onRetry = { candidate -> updateCoordinator.startUpdate(candidate) },
            onOpenManualDownload = { url ->
                launchIntentSafely(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                    "GitHub Releases を開けませんでした。",
                )
            },
        )
    }
}
