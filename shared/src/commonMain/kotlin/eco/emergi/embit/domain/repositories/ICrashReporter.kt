package eco.emergi.embit.domain.repositories

/**
 * Crash/error reporting façade (card EMBIT-A7), backed by Sentry on Android
 * (`eco.emergi.embit.data.sentry.SentryCrashReporter`). Reports nothing until
 * [updateConsent] is called with `true`, and stops reporting again as soon as it is called
 * with `false`, so crash reporting always tracks the user's current consent rather than
 * whatever was true when the app started.
 */
interface ICrashReporter {
    /** Starts (true) or stops (false) reporting; a no-op while the flavor's DSN is empty. */
    fun updateConsent(granted: Boolean)
    fun recordException(throwable: Throwable)
    fun log(message: String)
    fun setTag(key: String, value: String)
    fun setUserId(userId: String?)
}
