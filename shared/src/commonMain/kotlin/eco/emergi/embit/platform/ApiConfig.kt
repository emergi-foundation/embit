package eco.emergi.embit.platform

/**
 * Base URL of the emrgi backend for the running build flavor/environment.
 * androidApp supplies the value from its own BuildConfig.API_BASE_URL via Koin.
 */
expect class ApiConfig(baseUrl: String) {
    val baseUrl: String
}
