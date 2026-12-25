package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EmrgiAnalyticsTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    private fun buildAnalytics(
        tokenStore: FakeTokenStore = FakeTokenStore(initialToken = "abc123"),
        onRequest: (HttpRequestData) -> Unit = {}
    ): Pair<EmrgiAnalytics, () -> Int> {
        var requestCount = 0
        val engine = MockEngine { request ->
            requestCount += 1
            onRequest(request)
            respond(content = "{}", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = DefaultSignedOutSignal()
        )
        return EmrgiAnalytics(apiClient, tokenStore) to { requestCount }
    }

    @Test
    fun `without consent no event is ever sent`() = runTest(UnconfinedTestDispatcher()) {
        val (analytics, requestCount) = buildAnalytics()

        repeat(60) { analytics.track(EmrgiAnalyticsEvents.APP_OPEN) }
        analytics.flush()

        assertEquals(0, requestCount())
    }

    @Test
    fun `in local-only mode (no bearer token) no event is ever sent`() = runTest(UnconfinedTestDispatcher()) {
        val (analytics, requestCount) = buildAnalytics(tokenStore = FakeTokenStore(initialToken = null))
        analytics.setConsentGranted(true)

        analytics.track(EmrgiAnalyticsEvents.APP_OPEN)
        analytics.flush()

        assertEquals(0, requestCount())
    }

    @Test
    fun `49 queued events are not sent until flush is called`() = runTest(UnconfinedTestDispatcher()) {
        val (analytics, requestCount) = buildAnalytics()
        analytics.setConsentGranted(true)

        repeat(49) { analytics.track(EmrgiAnalyticsEvents.SYNC_COMPLETED) }
        assertEquals(0, requestCount())

        analytics.flush()
        assertEquals(1, requestCount())
    }

    @Test
    fun `the 50th queued event auto-flushes a batch of 50`() = runTest(UnconfinedTestDispatcher()) {
        var sentCount = 0
        val (analytics, requestCount) = buildAnalytics(onRequest = { request ->
            val body = (request.body as TextContent).text
            sentCount = Regex(Regex.escape(EmrgiAnalyticsEvents.VPP_EVENT_SHOWN)).findAll(body).count()
        })
        analytics.setConsentGranted(true)

        repeat(50) { analytics.track(EmrgiAnalyticsEvents.VPP_EVENT_SHOWN) }

        assertEquals(1, requestCount())
        assertEquals(50, sentCount)
    }

    @Test
    fun `51 events auto-flush 50 and leave 1 queued for the next flush`() = runTest(UnconfinedTestDispatcher()) {
        val (analytics, requestCount) = buildAnalytics()
        analytics.setConsentGranted(true)

        repeat(51) { analytics.track(EmrgiAnalyticsEvents.VPP_EVENT_PARTICIPATED) }
        assertEquals(1, requestCount())

        analytics.flush()
        assertEquals(2, requestCount())
    }
}
