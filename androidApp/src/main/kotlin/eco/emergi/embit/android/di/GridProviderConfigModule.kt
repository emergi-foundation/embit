package eco.emergi.embit.android.di

import eco.emergi.embit.android.BuildConfig
import eco.emergi.embit.platform.GridProviderConfig
import org.koin.dsl.module

/**
 * Koin (not Hilt) module: supplies [GridProviderConfig] from this build's
 * BuildConfig.WATTTIME_API_KEY and BuildConfig.DEBUG, mirroring [apiConfigModule] and
 * [sentryConfigModule]. An empty API key (the default, since no key is committed to the repo)
 * means WattTimeProvider.fromConfig falls back to labeled sample data in debug builds only, and
 * reports grid status as unavailable in release builds.
 */
val gridProviderConfigModule = module {
    single {
        GridProviderConfig(
            wattTimeApiKey = BuildConfig.WATTTIME_API_KEY.ifBlank { null },
            isDebugBuild = BuildConfig.DEBUG
        )
    }
}
