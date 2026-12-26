package eco.emergi.embit.data.sentry

import android.content.Context
import eco.emergi.embit.platform.SentryConfig
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Records calls instead of touching the real Sentry Android SDK, which needs a live runtime. */
private class FakeSentryBridge : SentryBridge {
    var initCount = 0
    var closeCount = 0
    val exceptions = mutableListOf<Throwable>()
    val breadcrumbs = mutableListOf<String>()
    val tags = mutableListOf<Pair<String, String>>()
    val userIds = mutableListOf<String?>()
    var lastDsn: String? = null
    var lastEnvironment: String? = null

    override fun init(context: Context, dsn: String, environment: String) {
        initCount += 1
        lastDsn = dsn
        lastEnvironment = environment
    }

    override fun close() {
        closeCount += 1
    }

    override fun captureException(throwable: Throwable) {
        exceptions.add(throwable)
    }

    override fun addBreadcrumb(message: String) {
        breadcrumbs.add(message)
    }

    override fun setTag(key: String, value: String) {
        tags.add(key to value)
    }

    override fun setUser(userId: String?) {
        userIds.add(userId)
    }
}

class SentryCrashReporterTest {

    private val context: Context = mockk(relaxed = true)

    private fun reporter(
        dsn: String,
        environment: String = "staging",
        bridge: FakeSentryBridge = FakeSentryBridge()
    ) = SentryCrashReporter(context, SentryConfig(dsn, environment), bridge) to bridge

    @Test
    fun `consent off never initializes Sentry and drops events`() {
        val (reporter, bridge) = reporter(dsn = "https://key@sentry.example/1")

        reporter.recordException(RuntimeException("boom"))
        reporter.log("hello")

        assertEquals(0, bridge.initCount)
        assertTrue(bridge.exceptions.isEmpty())
        assertTrue(bridge.breadcrumbs.isEmpty())
    }

    @Test
    fun `consent granted initializes Sentry exactly once, even if granted again`() {
        val (reporter, bridge) = reporter(dsn = "https://key@sentry.example/1")

        reporter.updateConsent(true)
        reporter.updateConsent(true)

        assertEquals(1, bridge.initCount)
        assertEquals("https://key@sentry.example/1", bridge.lastDsn)
    }

    @Test
    fun `consent revoked closes Sentry and drops further events`() {
        val (reporter, bridge) = reporter(dsn = "https://key@sentry.example/1")

        reporter.updateConsent(true)
        reporter.updateConsent(false)
        reporter.recordException(RuntimeException("should be dropped"))

        assertEquals(1, bridge.closeCount)
        assertTrue(bridge.exceptions.isEmpty())
    }

    @Test
    fun `events recorded after consent is granted reach the bridge`() {
        val (reporter, bridge) = reporter(dsn = "https://key@sentry.example/1")

        reporter.updateConsent(true)
        val error = RuntimeException("tracked")
        reporter.recordException(error)
        reporter.log("breadcrumb")
        reporter.setTag("k", "v")
        reporter.setUserId("user-1")

        assertEquals(listOf<Throwable>(error), bridge.exceptions.toList())
        assertEquals(listOf("breadcrumb"), bridge.breadcrumbs)
        assertEquals(listOf("k" to "v"), bridge.tags)
        assertEquals(listOf<String?>("user-1"), bridge.userIds.toList())
    }

    @Test
    fun `consent granted passes this flavor's environment to Sentry init`() {
        val (reporter, bridge) = reporter(dsn = "https://key@sentry.example/1", environment = "staging")

        reporter.updateConsent(true)

        assertEquals("staging", bridge.lastEnvironment)
    }

    @Test
    fun `a blank DSN is a no-op, even when consent is granted`() {
        val (reporter, bridge) = reporter(dsn = "")

        reporter.updateConsent(true)
        reporter.recordException(RuntimeException("never sent"))

        assertEquals(0, bridge.initCount)
        assertTrue(bridge.exceptions.isEmpty())
    }
}
