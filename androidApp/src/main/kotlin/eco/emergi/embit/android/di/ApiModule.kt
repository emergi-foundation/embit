package eco.emergi.embit.android.di

import eco.emergi.embit.android.BuildConfig
import eco.emergi.embit.platform.ApiConfig
import org.koin.dsl.module

/**
 * Supplies [ApiConfig] from this build flavor's BuildConfig.API_BASE_URL. Lives in androidApp
 * (not shared/platformModule) because shared's androidMain cannot see androidApp's generated
 * BuildConfig class.
 */
val apiConfigModule = module {
    single { ApiConfig(baseUrl = BuildConfig.API_BASE_URL) }
}
