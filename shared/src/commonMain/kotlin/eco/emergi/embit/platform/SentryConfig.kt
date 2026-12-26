package eco.emergi.embit.platform

/**
 * Per-flavor Sentry DSN, supplied by the Android app's BuildConfig via Koin (mirrors
 * [ApiConfig]). An empty [dsn] disables [eco.emergi.embit.domain.repositories.ICrashReporter]
 * entirely, so a flavor with no DSN configured never reports. [environment] is the SDK's own
 * environment field (Sentry's Environment filter), not just a tag, so events from a staging
 * build are distinguishable from production in the Sentry UI.
 */
data class SentryConfig(val dsn: String, val environment: String)
