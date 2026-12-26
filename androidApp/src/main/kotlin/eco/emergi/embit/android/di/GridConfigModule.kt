package eco.emergi.embit.android.di

import eco.emergi.embit.android.BuildConfig
import eco.emergi.embit.platform.GridConfig
import org.koin.dsl.module

/**
 * Koin (not Hilt) module: supplies [GridConfig] from this flavor's BuildConfig.WATTTIME_API_KEY
 * and the standard BuildConfig.DEBUG flag, mirroring [apiConfigModule]. A blank key means no
 * provider is configured; [GridConfig.allowSampleData] is true only for debug builds, so a
 * release build with no key reports grid status as unavailable instead of showing sample data.
 */
val gridConfigModule = module {
    single {
        GridConfig(
            wattTimeApiKey = BuildConfig.WATTTIME_API_KEY.ifBlank { null },
            allowSampleData = BuildConfig.DEBUG
        )
    }
}
