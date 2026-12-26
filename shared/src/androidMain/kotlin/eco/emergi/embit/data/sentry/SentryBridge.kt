package eco.emergi.embit.data.sentry

import android.content.Context
import io.sentry.Sentry
import io.sentry.android.core.SentryAndroid
import io.sentry.protocol.User

/**
 * Thin wrapper around the static `io.sentry` APIs so [SentryCrashReporter] can be unit-tested
 * with a fake instead of initializing the real Sentry Android SDK (which needs a live
 * Android runtime) in a JVM unit test.
 */
interface SentryBridge {
    fun init(context: Context, dsn: String, environment: String)
    fun close()
    fun captureException(throwable: Throwable)
    fun addBreadcrumb(message: String)
    fun setTag(key: String, value: String)
    fun setUser(userId: String?)
}

class DefaultSentryBridge : SentryBridge {
    override fun init(context: Context, dsn: String, environment: String) {
        SentryAndroid.init(context) { options ->
            options.dsn = dsn
            options.environment = environment
        }
    }

    override fun close() = Sentry.close()

    override fun captureException(throwable: Throwable) {
        Sentry.captureException(throwable)
    }

    override fun addBreadcrumb(message: String) {
        Sentry.addBreadcrumb(message)
    }

    override fun setTag(key: String, value: String) {
        Sentry.setTag(key, value)
    }

    override fun setUser(userId: String?) {
        Sentry.setUser(userId?.let { User().apply { id = it } })
    }
}
