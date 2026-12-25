package eco.emergi.embit.android.di

import eco.emergi.embit.android.BuildConfig
import eco.emergi.embit.platform.ApiConfig
import org.koin.dsl.module

/**
 * Koin (not Hilt) module: supplies [ApiConfig] from this flavor's BuildConfig.API_BASE_URL.
 * Shared/androidMain cannot see androidApp's generated BuildConfig class, so this value must
 * flow from androidApp into the shared Koin graph via this module, passed to startKoin()
 * alongside sharedModule and platformModule() in EmbitApplication.
 */
val apiConfigModule = module {
    single { ApiConfig(baseUrl = BuildConfig.API_BASE_URL) }
}
