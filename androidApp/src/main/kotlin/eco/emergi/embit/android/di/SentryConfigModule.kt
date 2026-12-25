package eco.emergi.embit.android.di

import eco.emergi.embit.android.BuildConfig
import eco.emergi.embit.platform.SentryConfig
import org.koin.dsl.module

/**
 * Koin (not Hilt) module: supplies [SentryConfig] from this flavor's BuildConfig.SENTRY_DSN,
 * mirroring [apiConfigModule]. An empty DSN (the default for dev/staging) disables
 * [eco.emergi.embit.domain.repositories.ICrashReporter] entirely.
 */
val sentryConfigModule = module {
    single { SentryConfig(dsn = BuildConfig.SENTRY_DSN) }
}
