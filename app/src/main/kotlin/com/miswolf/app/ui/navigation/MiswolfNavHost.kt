package com.miswolf.app.ui.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.miswolf.app.ui.screens.CalibrationModal
import com.miswolf.app.ui.screens.DiagnosisScreen
import com.miswolf.app.ui.screens.HomeScreen
import com.miswolf.app.ui.screens.SingScreen
import com.miswolf.app.ui.state.DiagnosisUiEvent
import com.miswolf.app.ui.state.HomeUiEvent
import com.miswolf.app.ui.state.UiEffect
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.app.ui.viewmodel.CalibrationViewModel
import com.miswolf.app.ui.viewmodel.DiagnosisViewModel
import com.miswolf.app.ui.viewmodel.HomeViewModel
import com.miswolf.app.ui.viewmodel.SingViewModel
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
    onOpenSettings: () -> Unit = {},
    onShowMessage: (String) -> Unit = {},
) {
    NavHost(
        navController = navController,
        startDestination = HomeRoute,
        modifier = modifier,
    ) {
        composable<HomeRoute> {
            val homeViewModel: HomeViewModel = viewModel()
            val state by homeViewModel.uiState.collectAsState()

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
                        else -> homeViewModel.onEvent(event)
                    }
                },
            )
        }

        composable<KaraokeRoute> {
            KaraokePlaceholderScreen()
        }

        composable<GrowthRoute> {
            GrowthPlaceholderScreen()
        }

        composable<SingRoute> {
            val singViewModel: SingViewModel = viewModel()
            val state by singViewModel.uiState.collectAsState()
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
            )

            SingScreen(
                state = state,
                frameState = singViewModel.frameState,
                onEvent = singViewModel::onEvent,
                onPollFrame = singViewModel::pollRealtimeFrame,
            )
        }

        composable<DiagnosisRoute> {
            val diagnosisViewModel: DiagnosisViewModel = viewModel()
            val state by diagnosisViewModel.uiState.collectAsState()
            val lifecycleOwner = LocalLifecycleOwner.current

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
        val calibrationViewModel: CalibrationViewModel = viewModel()
        val calibrationState by calibrationViewModel.uiState.collectAsState()

        CollectUiEffects(
            effects = calibrationViewModel.effects,
            navController = navController,
            onShowMessage = onShowMessage,
            onNavigateBack = onDismissCalibration,
        )

        CalibrationModal(
            state = calibrationState,
            onEvent = calibrationViewModel::onEvent,
            onDismiss = onDismissCalibration,
        )
    }
}

@Composable
private fun CollectUiEffects(
    effects: Flow<UiEffect>,
    navController: NavHostController,
    onShowMessage: (String) -> Unit,
    onNavigateRoute: ((Any) -> Unit)? = null,
    onNavigateBack: (() -> Unit)? = null,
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
                        UiEffect.LaunchSafAudioPicker -> Unit
                        UiEffect.ShowDiscardRecordingDialog -> Unit
                    }
                }
            }
        }
    }
}

@Composable
fun KaraokePlaceholderScreen(modifier: Modifier = Modifier) {
    val colors = MiswolfTokens.colors
    val spacing = MiswolfTokens.spacing
    val typography = MiswolfTokens.typography

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )
            .padding(
                start = spacing.screenMargin,
                end = spacing.screenMargin,
                top = spacing.topBreathingMain,
            ),
        verticalArrangement = Arrangement.spacedBy(spacing.md),
    ) {
        Text(
            text = "カラオケ",
            style = typography.display,
            color = colors.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = "曲を追加して伴奏付きの計測を行えます。",
            style = typography.body,
            color = colors.inkSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun GrowthPlaceholderScreen(modifier: Modifier = Modifier) {
    val colors = MiswolfTokens.colors
    val spacing = MiswolfTokens.spacing
    val typography = MiswolfTokens.typography

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )
            .padding(
                start = spacing.screenMargin,
                end = spacing.screenMargin,
                top = spacing.topBreathingMain,
            ),
        verticalArrangement = Arrangement.spacedBy(spacing.md),
    ) {
        Text(
            text = "推移",
            style = typography.display,
            color = colors.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = "過去の計測履歴と変化を確認できます。",
            style = typography.body,
            color = colors.inkSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
