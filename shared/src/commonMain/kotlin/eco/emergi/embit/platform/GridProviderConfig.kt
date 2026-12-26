package eco.emergi.embit.platform

/**
 * Grid data provider configuration, supplied by the Android app's BuildConfig via Koin (mirrors
 * [ApiConfig], [SentryConfig]). A blank/null [wattTimeApiKey] means no working provider is
 * configured; [eco.emergi.embit.domain.api.providers.WattTimeProvider.fromConfig] then only
 * falls back to labeled sample data when [isDebugBuild] is true, and reports grid status as
 * unavailable otherwise (release builds never show sample data as real).
 */
data class GridProviderConfig(
    val wattTimeApiKey: String?,
    val isDebugBuild: Boolean
)
