package eco.emergi.embit.platform

/**
 * Per-flavor Sentry DSN, supplied by the Android app's BuildConfig via Koin (mirrors
 * [ApiConfig]). An empty [dsn] disables [eco.emergi.embit.domain.repositories.ICrashReporter]
 * entirely, so a flavor with no DSN configured never reports.
 */
data class SentryConfig(val dsn: String)
