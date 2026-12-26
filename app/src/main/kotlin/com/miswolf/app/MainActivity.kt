package com.miswolf.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.miswolf.app.ui.components.MiswolfBottomBar
import com.miswolf.app.ui.navigation.GrowthRoute
import com.miswolf.app.ui.navigation.HomeRoute
import com.miswolf.app.ui.navigation.KaraokeRoute
import com.miswolf.app.ui.navigation.MiswolfNavHost
import com.miswolf.app.ui.navigation.navigateToTopLevelTab
import com.miswolf.app.ui.theme.MiswolfTheme
import com.miswolf.app.ui.theme.MiswolfTokens
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MiswolfTheme {
                MiswolfRootApp()
            }
        }
    }
}

@Composable
private fun MiswolfRootApp() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showCalibrationModal by remember { mutableStateOf(false) }

    val currentTab = when {
        currentDestination?.hasRoute<HomeRoute>() == true -> 0
        currentDestination?.hasRoute<KaraokeRoute>() == true -> 1
        currentDestination?.hasRoute<GrowthRoute>() == true -> 2
        else -> -1
    }
    val showBottomBar = currentTab >= 0

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(MiswolfTokens.colors.canvas),
        containerColor = MiswolfTokens.colors.canvas,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            if (showBottomBar) {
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
            onShowMessage = { message ->
                scope.launch { snackbarHostState.showSnackbar(message) }
            },
        )
    }
}
