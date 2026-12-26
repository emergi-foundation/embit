package eco.emergi.embit.data.sentry

import android.content.Context
import eco.emergi.embit.domain.repositories.ICrashReporter
import eco.emergi.embit.platform.SentryConfig

/**
 * [ICrashReporter] backed by Sentry Android (replaces `CrashlyticsManager.kt`). Never reports
 * before [updateConsent] is called with `true` - the Sentry SDK is only initialized then - and
 * [updateConsent] with `false` closes it again, so a later crash/log/tag call is silently
 * dropped until consent is granted again. A blank [SentryConfig.dsn] (flavor has none
 * configured) makes every call a no-op, including [updateConsent] itself.
 */
class SentryCrashReporter(
    private val context: Context,
    private val config: SentryConfig,
    private val bridge: SentryBridge = DefaultSentryBridge()
) : ICrashReporter {
    private var initialized = false

    override fun updateConsent(granted: Boolean) {
        if (config.dsn.isBlank()) return

        if (granted && !initialized) {
            bridge.init(context, config.dsn, config.environment)
            initialized = true
        } else if (!granted && initialized) {
            bridge.close()
            initialized = false
        }
    }

    override fun recordException(throwable: Throwable) {
        if (!initialized) return
        bridge.captureException(throwable)
    }

    override fun log(message: String) {
        if (!initialized) return
        bridge.addBreadcrumb(message)
    }

    override fun setTag(key: String, value: String) {
        if (!initialized) return
        bridge.setTag(key, value)
    }

    override fun setUserId(userId: String?) {
        if (!initialized) return
        bridge.setUser(userId)
    }
}
