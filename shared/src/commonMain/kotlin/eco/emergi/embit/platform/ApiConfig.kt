package eco.emergi.embit.platform

/**
 * Backend base URL, supplied by the Android app's BuildConfig (per build flavor) via Koin.
 * No platform-specific behavior is required, so this is a plain holder rather than expect/actual.
 */
data class ApiConfig(val baseUrl: String)
