package eco.emergi.embit.android

import android.app.Application
import android.os.Build
import dagger.hilt.android.HiltAndroidApp
import eco.emergi.embit.android.BuildConfig
import eco.emergi.embit.android.analytics.CrashReporter
import eco.emergi.embit.android.services.AppStateManager
import eco.emergi.embit.android.services.BatteryWorkScheduler
import eco.emergi.embit.android.services.LocationBasedGridManager
import eco.emergi.embit.android.services.PredictiveChargingWorker
import eco.emergi.embit.android.di.apiConfigModule
import eco.emergi.embit.di.platformModule
import eco.emergi.embit.di.sharedModule
import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.data.emrgi.EmrgiAnalyticsEvents
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.repositories.IAnalyticsRepository
import eco.emergi.embit.domain.usecases.auth.ObserveAuthStateUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import javax.inject.Inject

/**
 * Application class for Embit.
 * Initializes Hilt for Android-specific DI and Koin for shared dependencies.
 *
 * IMPORTANT - Dependency Injection Architecture:
 * - Hilt: Used for Android-specific dependencies (Firebase, Android services)
 * - Koin: Used for shared/multiplatform dependencies (use cases, repositories)
 *
 * WARNING: Do NOT @Inject classes that have Koin dependencies in their constructors!
 * Hilt cannot resolve Koin dependencies, which will cause runtime crashes.
 * Instead, manually instantiate such classes after startKoin() completes.
 *
 * Safe to @Inject (Android-only dependencies):
 * - CrashReporter
 *
 * Must instantiate manually (depend on Koin):
 * - AppStateManager (needs ObserveAuthStateUseCase, BidirectionalSyncUseCase)
 * - LocationBasedGridManager (needs IUserPreferencesRepository)
 * - EmrgiAnalytics, EmrgiFeatureFlags (need EmrgiApiClient/TokenStore)
 */
@HiltAndroidApp
class EmbitApplication : Application() {

    // Safe: Hilt-provided, Android-only dependency
    @Inject
    lateinit var crashReporter: CrashReporter

    // Manual initialization required: These classes depend on Koin dependencies
    // NEVER add @Inject to these - it will crash the app at startup!
    private lateinit var appStateManager: AppStateManager
    private lateinit var locationBasedGridManager: LocationBasedGridManager
    private lateinit var emrgiAnalytics: EmrgiAnalytics

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()

        // Initialize Koin for shared dependencies
        startKoin {
            androidLogger(Level.ERROR)
            androidContext(this@EmbitApplication)
            modules(
                sharedModule,
                platformModule(),
                apiConfigModule
            )
        }

        // Initialize managers that depend on Koin dependencies
        // These can't be Hilt-injected because they need Koin use cases
        appStateManager = AppStateManager(
            context = this,
            observeAuthStateUseCase = GlobalContext.get().get(),
            bidirectionalSyncUseCase = GlobalContext.get().get()
        )

        locationBasedGridManager = LocationBasedGridManager(
            context = this,
            userPreferencesRepository = GlobalContext.get().get()
        )

        emrgiAnalytics = GlobalContext.get().get()

        // Initialize crash reporting (Sentry; a no-op while BuildConfig.SENTRY_DSN is blank)
        crashReporter.init(
            dsn = BuildConfig.SENTRY_DSN,
            environment = BuildConfig.ENVIRONMENT,
            release = BuildConfig.VERSION_NAME
        )

        // Initialize app state manager for automatic sync
        appStateManager.initialize()

        // Note: Grid region detection now happens in LocationPermissionScreen
        // during onboarding to request location permission from user

        // Schedule periodic battery monitoring
        BatteryWorkScheduler.schedulePeriodicMonitoring(this)

        // Schedule predictive charging recommendations
        PredictiveChargingWorker.schedule(this)

        // Schedule periodic charging session tracking
        BatteryWorkScheduler.scheduleChargingSessionTracking(this)

        // Schedule daily health metrics aggregation
        BatteryWorkScheduler.scheduleHealthMetricsAggregation(this)

        // Observe and apply analytics consent settings
        observeAnalyticsConsent()

        // Set user properties for existing authenticated users
        setUserPropertiesForAuthenticatedUser()
    }

    /**
     * Observe analytics consent changes and apply them to [EmrgiAnalytics]/[CrashReporter].
     */
    private fun observeAnalyticsConsent() {
        applicationScope.launch {
            try {
                val analyticsRepository = GlobalContext.get().get<IAnalyticsRepository>()

                analyticsRepository.getAnalyticsConsent()
                    .collectLatest { consent ->
                        emrgiAnalytics.setConsentGranted(consent.analyticsEnabled)
                        crashReporter.setReportingEnabled(consent.crashlyticsEnabled)
                        crashReporter.log("Analytics consent updated: $consent")
                    }
            } catch (e: Exception) {
                // Silently fail if consent observation fails
                crashReporter.logException(e)
            }
        }
    }

    /**
     * Track app open and tag the crash context for already-authenticated users on startup.
     */
    private fun setUserPropertiesForAuthenticatedUser() {
        applicationScope.launch {
            try {
                emrgiAnalytics.track(EmrgiAnalyticsEvents.APP_OPEN)

                val observeAuthStateUseCase = GlobalContext.get().get<ObserveAuthStateUseCase>()
                val authState = observeAuthStateUseCase().first()

                if (authState is AuthState.Authenticated) {
                    val user = authState.user
                    crashReporter.setUserId(user.uid)
                    crashReporter.setTag("device_model", Build.MODEL)
                    crashReporter.setTag("os_version", Build.VERSION.RELEASE)
                    crashReporter.log("User context set for authenticated user: ${user.uid}")
                }
            } catch (e: Exception) {
                // Silently fail if user context setup fails
                crashReporter.logException(e)
            }
        }
    }
}
