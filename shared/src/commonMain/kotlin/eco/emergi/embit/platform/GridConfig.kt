package eco.emergi.embit.platform

/**
 * Grid data provider configuration, supplied by the Android app's BuildConfig via Koin
 * (mirrors [ApiConfig]). [wattTimeApiKey] is null unless a real key was provided at build time
 * (never committed to the repo); [allowSampleData] is true only for debug builds, so release
 * builds never fall back to labeled sample data when no key is configured.
 */
data class GridConfig(val wattTimeApiKey: String?, val allowSampleData: Boolean)
