package eco.emergi.embit.android.analytics

import android.content.Context
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse

/**
 * Verifies [CrashReporter] is a no-op facade over Sentry while its DSN is blank, per
 * EMBIT-A7 ("CrashReporter is a no-op when the DSN is empty").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CrashReporterTest {

    @Test
    fun `an empty DSN leaves the reporter disabled`() {
        val reporter = CrashReporter(mockk(relaxed = true))

        reporter.init(dsn = "", environment = "dev", release = "1.0.0")

        assertFalse(reporter.enabled)
    }

    @Test
    fun `a blank DSN leaves the reporter disabled`() {
        val reporter = CrashReporter(mockk(relaxed = true))

        reporter.init(dsn = "   ", environment = "dev", release = "1.0.0")

        assertFalse(reporter.enabled)
    }

    @Test
    fun `calls made while disabled do not throw`() {
        val reporter = CrashReporter(mockk(relaxed = true))
        reporter.init(dsn = "", environment = "dev", release = "1.0.0")

        reporter.log("hello")
        reporter.logException(RuntimeException("boom"))
        reporter.setUserId("user-1")
        reporter.setTag("key", "value")
        reporter.setReportingEnabled(true)

        assertFalse(reporter.enabled)
    }
}
