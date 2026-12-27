package eco.emergi.embit.android

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import eco.emergi.embit.android.di.apiConfigModule
import eco.emergi.embit.android.di.gridProviderConfigModule
import eco.emergi.embit.android.di.sentryConfigModule
import eco.emergi.embit.android.services.AppStateManager
import eco.emergi.embit.android.services.BatteryWorkScheduler
import eco.emergi.embit.android.services.PredictiveChargingWorker
import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.di.platformModule
import eco.emergi.embit.di.sharedModule
import eco.emergi.embit.domain.repositories.ICrashReporter
import eco.emergi.embit.domain.usecases.analytics.ObserveCrashReportingConsentUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import kotlin.time.Duration.Companion.minutes

/**
 * Application class for Embit.
 * Initializes Hilt for Android-specific DI and Koin for shared dependencies.
 *
 * IMPORTANT - Dependency Injection Architecture:
 * - Hilt: Used for Android-specific dependencies (Android services)
 * - Koin: Used for shared/multiplatform dependencies (use cases, repositories)
 *
 * WARNING: Do NOT @Inject classes that have Koin dependencies in their constructors!
 * Hilt cannot resolve Koin dependencies, which will cause runtime crashes. [emrgiAnalytics]
 * and [crashReporter] below are therefore resolved via Koin's own `by inject()`, not Hilt's
 * `@Inject`, even though this class itself is `@HiltAndroidApp`.
 *
 * Must instantiate manually (depend on Koin):
 * - AppStateManager (needs TokenStore, BidirectionalSyncUseCase, GetSyncSettingsUseCase,
 *   IAppSettingsRepository, EmrgiSessionRepository, IAuthRepository, SignedOutSignal,
 *   BearerValidationGate)
 */
@HiltAndroidApp
class EmbitApplication : Application() {

    // Koin, not Hilt - see the DI boundary warning above.
    private val emrgiAnalytics: EmrgiAnalytics by inject()
    private val crashReporter: ICrashReporter by inject()

    // Manual initialization required: depends on Koin dependencies.
    // NEVER add @Inject to this - it will crash the app at startup!
    private lateinit var appStateManager: AppStateManager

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
                apiConfigModule,
                sentryConfigModule,
                gridProviderConfigModule
            )
        }

        // Initialize managers that depend on Koin dependencies
        // These can't be Hilt-injected because they need Koin use cases
        appStateManager = AppStateManager(
            context = this,
            tokenStore = GlobalContext.get().get(),
            bidirectionalSyncUseCase = GlobalContext.get().get(),
            getSyncSettingsUseCase = GlobalContext.get().get(),
            appSettingsRepository = GlobalContext.get().get(),
            sessionRepository = GlobalContext.get().get(),
            authRepository = GlobalContext.get().get(),
            signedOutSignal = GlobalContext.get().get(),
            bearerValidationGate = GlobalContext.get().get(),
            crashReporter = crashReporter
        )

        // Initialize app state manager for automatic sync
        appStateManager.initialize()

        // Note: Grid region selection now happens in GridRegionPickerScreen during
        // onboarding; the user picks it directly, with no location permission involved.

        // Schedule periodic battery monitoring
        BatteryWorkScheduler.schedulePeriodicMonitoring(this)

        // Schedule predictive charging recommendations
        PredictiveChargingWorker.schedule(this)

        // Schedule periodic charging session tracking
        BatteryWorkScheduler.scheduleChargingSessionTracking(this)

        // Schedule daily health metrics aggregation
        BatteryWorkScheduler.scheduleHealthMetricsAggregation(this)

        // Start/stop Sentry as crash-reporting consent changes
        observeCrashReportingConsent()

        // Periodically flush any queued analytics so a long-lived session doesn't just
        // accumulate events until it happens to hit MAX_BATCH_SIZE.
        startPeriodicAnalyticsFlush()

        applicationScope.launch { emrgiAnalytics.track(EmrgiAnalytics.APP_OPEN) }
    }

    /**
     * Observes [ObserveCrashReportingConsentUseCase] and starts/stops Sentry
     * ([ICrashReporter.updateConsent]) as crash-reporting consent changes. That use case
     * re-subscribes to the consent source on every auth change, so a sign-in that happens
     * after this collector starts is observed too, not just whatever was true at app start.
     */
    private fun observeCrashReportingConsent() {
        applicationScope.launch {
            val observeCrashReportingConsentUseCase = GlobalContext.get().get<ObserveCrashReportingConsentUseCase>()
            observeCrashReportingConsentUseCase().collectLatest { granted ->
                crashReporter.updateConsent(granted)
                crashReporter.setTag("app_version", BuildConfig.VERSION_NAME)
                crashReporter.setTag("environment", BuildConfig.ENVIRONMENT)
            }
        }
    }

    private fun startPeriodicAnalyticsFlush() {
        applicationScope.launch {
            while (isActive) {
                delay(5.minutes)
                emrgiAnalytics.flush()
            }
        }
    }
}
