package eco.emergi.embit.di

import android.content.Context
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import eco.emergi.embit.data.api.GridDataRepository
import eco.emergi.embit.data.emrgi.EmrgiAppSettingsRepository
import eco.emergi.embit.data.emrgi.EmrgiSyncRepository
import eco.emergi.embit.data.firebase.FirebaseAnalyticsRepository
import eco.emergi.embit.data.firebase.FirebaseAuthRepository
import eco.emergi.embit.data.firebase.FirebaseFeedbackRepository
import eco.emergi.embit.data.local.DatabaseDriverFactory
import eco.emergi.embit.data.repositories.VppRepositoryImpl
import eco.emergi.embit.data.sentry.SentryCrashReporter
import eco.emergi.embit.domain.api.providers.WattTimeProvider
import eco.emergi.embit.domain.repositories.BatteryMonitorServiceFactory
import eco.emergi.embit.domain.repositories.IAnalyticsConsentRepository
import eco.emergi.embit.domain.repositories.IAnalyticsRepository
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.ICrashReporter
import eco.emergi.embit.domain.repositories.IFeedbackRepository
import eco.emergi.embit.domain.repositories.IGridDataProvider
import eco.emergi.embit.domain.repositories.IGridDataRepository
import eco.emergi.embit.domain.repositories.IParticipationSettingsRepository
import eco.emergi.embit.domain.repositories.ISyncRepository
import eco.emergi.embit.domain.repositories.ISyncSettingsRepository
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import eco.emergi.embit.domain.repositories.IVppRepository
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.SyncBatteryDataUseCase
import eco.emergi.embit.domain.vpp.AndroidVppControlExecutor
import eco.emergi.embit.domain.vpp.VppControlExecutor
import eco.emergi.embit.platform.AndroidDeviceIdentity
import eco.emergi.embit.platform.AndroidTokenStore
import eco.emergi.embit.platform.DeviceIdentity
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import org.koin.core.module.Module
import org.koin.dsl.binds
import org.koin.dsl.module

/**
 * Android platform-specific Koin module.
 * Provides Android Context and platform implementations.
 */
actual fun platformModule(): Module = module {
    // Context should be provided when initializing Koin in the Android app
    // single<Context> { androidContext() }

    single {
        DatabaseDriverFactory(context = get())
    }

    single {
        BatteryMonitorServiceFactory(context = get())
    }

    // emrgi API client platform wiring
    single<DeviceIdentity> {
        AndroidDeviceIdentity(context = get())
    }

    single<TokenStore> {
        AndroidTokenStore(context = get())
    }

    single<HttpClientEngine> {
        OkHttp.create()
    }

    // Crash reporting (Sentry, replaces CrashlyticsManager); DSN comes from androidApp's
    // BuildConfig via the sentryConfigModule Koin module (mirrors apiConfigModule).
    single<ICrashReporter> {
        SentryCrashReporter(context = get(), config = get())
    }

    // Auth Repository (Firebase)
    single<IAuthRepository> {
        FirebaseAuthRepository()
    }

    // App settings (sync settings, user preferences, participation settings, analytics
    // consent): one GET/PUT /api/v1/me/app-settings document, one Koin singleton bound to all
    // four repository interfaces plus the cross-cutting retry-pending-writes interface.
    single {
        EmrgiAppSettingsRepository(
            apiClient = get(),
            syncStateStore = get(),
            tokenStore = get(),
            authRepository = get()
        )
    } binds arrayOf(
        IUserPreferencesRepository::class,
        ISyncSettingsRepository::class,
        IParticipationSettingsRepository::class,
        IAnalyticsConsentRepository::class,
        IAppSettingsRepository::class
    )

    // Sync Repository (emrgi backend)
    single<ISyncRepository> {
        EmrgiSyncRepository(
            apiClient = get(),
            batteryRepository = get(),
            syncStateStore = get(),
            tokenStore = get()
        )
    }

    // Feedback Repository (Firestore)
    single<IFeedbackRepository> {
        FirebaseFeedbackRepository(
            firestore = Firebase.firestore,
            auth = Firebase.auth
        )
    }

    // Analytics Repository (Firestore)
    single<IAnalyticsRepository> {
        FirebaseAnalyticsRepository(
            firestore = Firebase.firestore,
            auth = Firebase.auth
        )
    }

    // Grid Data Provider (WattTime); config (API key, debug flag) comes from androidApp's
    // BuildConfig via the gridProviderConfigModule Koin module (mirrors apiConfigModule). Sample
    // data is only ever generated in a debug build with no API key configured - see
    // WattTimeProvider.fromConfig.
    single<IGridDataProvider> {
        WattTimeProvider.fromConfig(get())
    }

    // Grid Data Repository (Backend API)
    single<IGridDataRepository> {
        GridDataRepository(
            authRepository = get(),
            userPreferencesRepository = get(),
            gridDataProvider = get()
        )
    }

    // VPP Control Executor (Android power control)
    single<VppControlExecutor> {
        AndroidVppControlExecutor(
            context = get(),
            authRepository = get(),
            deviceIdentity = get()
        )
    }

    // VPP Repository (Firestore)
    single<IVppRepository> {
        val userId = Firebase.auth.currentUser?.uid ?: "anonymous"
        val userPrefsRepo: IUserPreferencesRepository = get()
        // Get location from user preferences, default to CAISO_NORTH if not available
        val userLocation = runCatching {
            kotlinx.coroutines.runBlocking {
                userPrefsRepo.getUserPreferences().getOrNull()?.location ?: "CAISO_NORTH"
            }
        }.getOrDefault("CAISO_NORTH")

        VppRepositoryImpl(
            firestore = Firebase.firestore,
            userId = userId,
            userLocation = userLocation
        )
    }

    // Android-specific sync use cases
    factory {
        SyncBatteryDataUseCase(
            syncRepository = get(),
            batteryRepository = get(),
            authRepository = get(),
            context = get(),
            deviceIdentity = get(),
            appSettingsRepository = get()
        )
    }

    factory {
        BidirectionalSyncUseCase(
            syncRepository = get(),
            batteryRepository = get(),
            uploadUseCase = get(),
            importUseCase = get()
        )
    }
}
