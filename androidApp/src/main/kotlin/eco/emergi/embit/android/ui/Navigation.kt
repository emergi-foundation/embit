package eco.emergi.embit.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.data.emrgi.EmrgiFeatureFlags
import eco.emergi.embit.android.ui.components.SolarPoweredIndicator
import eco.emergi.embit.android.ui.screens.*
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.GridStatus
import eco.emergi.embit.domain.usecases.auth.ObserveAuthStateUseCase
import eco.emergi.embit.domain.usecases.grid.ObserveGridStatusUseCase
import kotlinx.coroutines.flow.collectLatest
import org.koin.compose.koinInject

/**
 * Main app composable with navigation
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmbitApp() {
    val emrgiAnalytics: EmrgiAnalytics = koinInject()
    val featureFlags: EmrgiFeatureFlags = koinInject()

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    // embit_vpp_v1 feature flag (EmrgiFeatureFlags, 15-minute TTL cache)
    var vppEnabled by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        vppEnabled = featureFlags.isEnabled("embit_vpp_v1")
    }

    // Auto sign-in: Observe auth state and navigate accordingly
    val observeAuthStateUseCase: ObserveAuthStateUseCase = koinInject()
    var authChecked by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        observeAuthStateUseCase().collectLatest { authState ->
            if (!authChecked) {
                authChecked = true
                // Auto-navigate to Monitor if already authenticated
                if (authState is AuthState.Authenticated && currentRoute == Screen.Login.route) {
                    navController.navigate(Screen.Monitor.route) {
                        popUpTo(Screen.Login.route) { inclusive = true }
                    }
                }
            }
        }
    }

    // Observe grid status globally for solar indicator
    val observeGridStatusUseCase: ObserveGridStatusUseCase = koinInject()
    var gridStatus by remember { mutableStateOf<GridStatus?>(null) }

    LaunchedEffect(Unit) {
        observeGridStatusUseCase().collectLatest { status ->
            gridStatus = status
        }
    }

    // Determine if we should show bottom bar (hide on auth screens and onboarding)
    val showBottomBar = currentRoute !in listOf(
        Screen.Login.route,
        Screen.SignUp.route,
        Screen.Profile.route,
        Screen.ForgotPassword.route,
        Screen.PreferencesSetup.route,
        Screen.LocationPermission.route,
        Screen.AnalyticsConsent.route
    )

    // Build bottom nav items dynamically based on feature flags
    val dynamicBottomNavItems = remember(vppEnabled) {
        buildList {
            add(Screen.Monitor)
            add(Screen.History)
            add(Screen.Health)
            if (vppEnabled) {
                add(Screen.Vpp)
            }
            add(Screen.Settings)
        }
    }

    Scaffold(
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    val currentDestination = navBackStackEntry?.destination

                    dynamicBottomNavItems.forEach { screen ->
                        NavigationBarItem(
                            icon = { Icon(screen.icon!!, contentDescription = screen.label) },
                            label = { Text(screen.label) },
                            selected = currentDestination?.hierarchy?.any { it.route == screen.route } == true,
                            onClick = {
                                navController.navigate(screen.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier.padding(innerPadding)
        ) {
            // Solar-powered indicator at the top (visible at all times)
            SolarPoweredIndicator(gridStatus = gridStatus)

            // Main navigation content
            NavHost(
                navController = navController,
                startDestination = Screen.Login.route
            ) {
            composable(Screen.Monitor.route) {
                BatteryMonitorScreen()
            }
            composable(Screen.History.route) {
                BatteryHistoryScreen()
            }
            composable(Screen.Health.route) {
                BatteryHealthScreen()
            }
            composable(Screen.Vpp.route) {
                VppScreen(featureFlags = featureFlags)
            }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    onNavigateToLogin = {
                        navController.navigate(Screen.Login.route)
                    },
                    onNavigateToProfile = {
                        navController.navigate(Screen.Profile.route)
                    },
                    onNavigateToPrivacySettings = {
                        navController.navigate(Screen.AnalyticsConsent.route)
                    }
                )
            }

            // Auth screens
            composable(Screen.Login.route) {
                LoginScreen(
                    emrgiAnalytics = emrgiAnalytics,
                    onNavigateToSignUp = {
                        navController.navigate(Screen.SignUp.route)
                    },
                    onNavigateToForgotPassword = {
                        navController.navigate(Screen.ForgotPassword.route)
                    },
                    onLoginSuccess = { isNewUser ->
                        if (isNewUser) {
                            navController.navigate(Screen.PreferencesSetup.route) {
                                popUpTo(Screen.Login.route) { inclusive = true }
                            }
                        } else {
                            navController.navigate(Screen.Monitor.route) {
                                popUpTo(Screen.Login.route) { inclusive = true }
                            }
                        }
                    }
                )
            }

            composable(Screen.SignUp.route) {
                SignUpScreen(
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onSignUpSuccess = { isNewUser ->
                        // Always show preferences setup for new sign-ups
                        navController.navigate(Screen.PreferencesSetup.route) {
                            popUpTo(Screen.SignUp.route) { inclusive = true }
                        }
                    }
                )
            }

            composable(Screen.PreferencesSetup.route) {
                PreferencesSetupScreen(
                    onComplete = {
                        // After preferences, request location permission
                        navController.navigate(Screen.LocationPermission.route) {
                            popUpTo(Screen.PreferencesSetup.route) { inclusive = true }
                        }
                    }
                )
            }

            composable(Screen.LocationPermission.route) {
                LocationPermissionScreen(
                    onComplete = {
                        navController.navigate(Screen.AnalyticsConsent.route) {
                            popUpTo(Screen.LocationPermission.route) { inclusive = true }
                        }
                    }
                )
            }

            composable(Screen.AnalyticsConsent.route) {
                AnalyticsConsentScreen(
                    onComplete = {
                        navController.navigate(Screen.Monitor.route) {
                            popUpTo(Screen.AnalyticsConsent.route) { inclusive = true }
                        }
                    },
                    onSkip = {
                        navController.navigate(Screen.Monitor.route) {
                            popUpTo(Screen.AnalyticsConsent.route) { inclusive = true }
                        }
                    }
                )
            }

            composable(Screen.Profile.route) {
                ProfileScreen(
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onSignOut = {
                        navController.navigate(Screen.Monitor.route) {
                            popUpTo(navController.graph.findStartDestination().id)
                        }
                    }
                )
            }
        }
        }
    }
}

/**
 * Navigation destinations
 */
sealed class Screen(val route: String, val label: String = "", val icon: ImageVector? = null) {
    // Bottom navigation screens
    data object Monitor : Screen("monitor", "Monitor", Icons.Default.BatteryChargingFull)
    data object History : Screen("history", "History", Icons.Default.Analytics)
    data object Health : Screen("health", "Health", Icons.Default.Favorite)
    data object Vpp : Screen("vpp", "Grid", Icons.Default.ElectricBolt)
    data object Settings : Screen("settings", "Settings", Icons.Default.Settings)

    // Auth screens (not in bottom nav)
    data object Login : Screen("login")
    data object SignUp : Screen("signup")
    data object Profile : Screen("profile")
    data object ForgotPassword : Screen("forgot_password")
    data object PreferencesSetup : Screen("preferences_setup")
    data object LocationPermission : Screen("location_permission")
    data object AnalyticsConsent : Screen("analytics_consent")
}

private val bottomNavItems = listOf(
    Screen.Monitor,
    Screen.History,
    Screen.Health,
    Screen.Vpp,
    Screen.Settings
)
