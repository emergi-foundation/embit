package eco.emergi.embit.android.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import eco.emergi.embit.android.services.AppStateManager
import eco.emergi.embit.data.emrgi.BearerValidationGate
import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.ICrashReporter
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.TokenStore
import org.koin.java.KoinJavaComponent.inject
import javax.inject.Singleton

/**
 * Hilt module for app-level services and managers.
 *
 * [EmrgiAnalytics] and [ICrashReporter] are Koin singletons (they depend on Koin-only types -
 * see the DI boundary note in EmbitApplication), bridged here via [org.koin.java.KoinJavaComponent.inject]
 * so Hilt-constructed classes (WorkManager `@HiltWorker`s) can still receive them through
 * ordinary constructor injection.
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideAppStateManager(
        @ApplicationContext context: Context
    ): AppStateManager {
        // Get Koin dependencies
        val tokenStore: TokenStore by inject(TokenStore::class.java)
        val bidirectionalSyncUseCase: BidirectionalSyncUseCase by inject(BidirectionalSyncUseCase::class.java)
        val getSyncSettingsUseCase: GetSyncSettingsUseCase by inject(GetSyncSettingsUseCase::class.java)
        val appSettingsRepository: IAppSettingsRepository by inject(IAppSettingsRepository::class.java)
        val sessionRepository: EmrgiSessionRepository by inject(EmrgiSessionRepository::class.java)
        val authRepository: IAuthRepository by inject(IAuthRepository::class.java)
        val signedOutSignal: SignedOutSignal by inject(SignedOutSignal::class.java)
        val bearerValidationGate: BearerValidationGate by inject(BearerValidationGate::class.java)
        val crashReporter: ICrashReporter by inject(ICrashReporter::class.java)

        return AppStateManager(
            context = context,
            tokenStore = tokenStore,
            bidirectionalSyncUseCase = bidirectionalSyncUseCase,
            getSyncSettingsUseCase = getSyncSettingsUseCase,
            appSettingsRepository = appSettingsRepository,
            sessionRepository = sessionRepository,
            authRepository = authRepository,
            signedOutSignal = signedOutSignal,
            bearerValidationGate = bearerValidationGate,
            crashReporter = crashReporter
        )
    }

    @Provides
    @Singleton
    fun provideBearerValidationGate(): BearerValidationGate {
        val gate: BearerValidationGate by inject(BearerValidationGate::class.java)
        return gate
    }

    @Provides
    @Singleton
    fun provideEmrgiAnalytics(): EmrgiAnalytics {
        val analytics: EmrgiAnalytics by inject(EmrgiAnalytics::class.java)
        return analytics
    }

    @Provides
    @Singleton
    fun provideCrashReporter(): ICrashReporter {
        val crashReporter: ICrashReporter by inject(ICrashReporter::class.java)
        return crashReporter
    }
}
