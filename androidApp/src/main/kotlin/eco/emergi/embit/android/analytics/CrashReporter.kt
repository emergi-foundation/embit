package eco.emergi.embit.android.analytics

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.sentry.Sentry
import io.sentry.android.core.SentryAndroid
import io.sentry.protocol.User
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Crash/error reporting facade over Sentry Android (replaces CrashlyticsManager.kt). A no-op
 * when the per-flavor DSN (`BuildConfig.SENTRY_DSN`) is blank, since EMBIT-R3/R4 provision the
 * real secret later; every method below is then a cheap early return instead of touching an
 * uninitialized Sentry client.
 */
@Singleton
class CrashReporter @Inject constructor(
    @ApplicationContext private val context: Context
) {
    var enabled: Boolean = false
        private set

    /** Call once at app start with `BuildConfig.SENTRY_DSN`/`ENVIRONMENT`/`VERSION_NAME`. */
    fun init(dsn: String, environment: String, release: String) {
        if (dsn.isBlank()) return
        SentryAndroid.init(context) { options ->
            options.dsn = dsn
            options.environment = environment
            options.release = release
        }
        enabled = true
    }

    /** Analytics-consent toggle, mirroring the old `setCrashlyticsEnabled`. */
    fun setReportingEnabled(enabled: Boolean) {
        this.enabled = enabled && Sentry.isEnabled()
    }

    fun setUserId(userId: String?) {
        if (!enabled) return
        Sentry.setUser(userId?.let { User().apply { id = it } })
    }

    fun setTag(key: String, value: String) {
        if (!enabled) return
        Sentry.setTag(key, value)
    }

    fun log(message: String) {
        if (!enabled) return
        Sentry.addBreadcrumb(message)
    }

    fun logException(throwable: Throwable) {
        if (!enabled) return
        Sentry.captureException(throwable)
    }
}
