package com.miswolf.app

import android.content.ComponentCallbacks2
import android.graphics.Color as AndroidColor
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.miswolf.app.ui.components.CoverArtCache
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

    val currentTab = when {
        currentDestination?.hasRoute<HomeRoute>() == true -> 0
        currentDestination?.hasRoute<KaraokeRoute>() == true -> 1
        currentDestination?.hasRoute<GrowthRoute>() == true -> 2
        else -> -1
    }
    val showBottomBar = currentTab >= 0
    val isStartupOverlayVisible = showStartupOverlay &&
        (currentDestination == null || currentDestination.hasRoute<HomeRoute>())

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .background(MiswolfTokens.colors.canvas)
                .then(if (isStartupOverlayVisible) Modifier.clearAndSetSemantics { } else Modifier),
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
                showCalibrationModal = showCalibrationModal,
                onOpenCalibration = { showCalibrationModal = true },
                onDismissCalibration = { showCalibrationModal = false },
                showSettingsSheet = showSettingsSheet,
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
    }
}
