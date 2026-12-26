package eco.emergi.embit.data.emrgi

import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.repositories.FakeAnalyticsRepository
import eco.emergi.embit.domain.repositories.IAnalyticsRepository
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
        analyticsRepository: FakeAnalyticsRepository = FakeAnalyticsRepository()
    ): Pair<EmrgiAnalytics, MutableList<Int>> {
        val batchSizes = mutableListOf<Int>()
        val engine = MockEngine { request ->
            val bodyText = (request.body as TextContent).text
            val count = Regex("\"name\"").findAll(bodyText).count()
            batchSizes.add(count)
            respond(content = """{"accepted":$count}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
        val analytics = EmrgiAnalytics(apiClient, analyticsRepository, tokenStore)
        return analytics to batchSizes
    }

    @Test
    fun `flush sends nothing without analytics consent`() = runTest(UnconfinedTestDispatcher()) {
        val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.minimalConsent())
        val (analytics, batchSizes) = buildAnalytics(analyticsRepository = repo)

        analytics.track("embit_app_open")
        analytics.flush()

        assertTrue(batchSizes.isEmpty(), "expected zero requests without consent")
    }

    @Test
    fun `flush sends nothing in local-only mode (no bearer)`() = runTest(UnconfinedTestDispatcher()) {
        val (analytics, batchSizes) = buildAnalytics(tokenStore = FakeTokenStore(initialToken = null))

        analytics.track("embit_app_open")
        analytics.flush()

        assertTrue(batchSizes.isEmpty(), "expected zero requests in local-only mode")
    }

    @Test
    fun `a partial batch of 3 events is delivered in a single request below the 50 threshold`() =
        runTest(UnconfinedTestDispatcher()) {
            val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
            val (analytics, batchSizes) = buildAnalytics(analyticsRepository = repo)

            analytics.track("embit_app_open")
            analytics.track("embit_login_requested")
            analytics.track("embit_login_completed")
            analytics.flush()

            assertEquals(listOf(3), batchSizes)
        }

    @Test
    fun `more than 50 queued events are sent in batches of at most 50`() = runTest(UnconfinedTestDispatcher()) {
        val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
        val (analytics, batchSizes) = buildAnalytics(analyticsRepository = repo)

        repeat(51) { analytics.track("embit_app_open") }
        analytics.flush()

        assertEquals(listOf(50, 1), batchSizes)
    }

    @Test
    fun `an empty queue is not flushed at all`() = runTest(UnconfinedTestDispatcher()) {
        val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
        val (analytics, batchSizes) = buildAnalytics(analyticsRepository = repo)

        analytics.flush()

        assertTrue(batchSizes.isEmpty())
    }

    @Test
    fun `flush sends nothing when a bearer is present but no consent document has ever been stored`() =
        runTest(UnconfinedTestDispatcher()) {
            // FakeAnalyticsRepository() defaults to AnalyticsConsent.default() - the same value
            // a real consent source (e.g. Firestore) produces when no document exists yet.
            val (analytics, batchSizes) = buildAnalytics()

            analytics.track("embit_app_open")
            analytics.flush()

            assertTrue(batchSizes.isEmpty(), "no stored consent decision must be treated as denied, not granted")
        }

    @Test
    fun `flush proceeds once consent has been explicitly granted`() = runTest(UnconfinedTestDispatcher()) {
        val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
        val (analytics, batchSizes) = buildAnalytics(analyticsRepository = repo)

        analytics.track("embit_app_open")
        analytics.flush()

        assertEquals(listOf(1), batchSizes)
    }

    @Test
    fun `events queued while allowed are dropped when consent is revoked before flush`() =
        runTest(UnconfinedTestDispatcher()) {
            val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
            val (analytics, batchSizes) = buildAnalytics(analyticsRepository = repo)

            analytics.track("embit_app_open")
            repo.setConsent(AnalyticsConsent.minimalConsent())
            analytics.flush()

            assertTrue(batchSizes.isEmpty(), "expected the queued event to be dropped, not sent")
        }

    @Test
    fun `events queued while allowed are dropped when the bearer is cleared before flush`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore(initialToken = "abc123")
            val (analytics, batchSizes) = buildAnalytics(tokenStore = tokenStore)

            analytics.track("embit_app_open")
            tokenStore.clear()
            analytics.flush()

            assertTrue(batchSizes.isEmpty(), "expected the queued event to be dropped, not sent")
        }

    @Test
    fun `a dropped flush clears the queue instead of resending on the next flush`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore(initialToken = "abc123")
            val (analytics, batchSizes) = buildAnalytics(tokenStore = tokenStore)

            analytics.track("embit_app_open")
            tokenStore.clear()
            analytics.flush() // dropped: no bearer

            tokenStore.saveToken("new-token")
            analytics.flush() // nothing left to send

            assertTrue(batchSizes.isEmpty())
        }

    @Test
    fun `flush rechecks consent before every batch - revoking after the first stops the second`() =
        runTest(UnconfinedTestDispatcher()) {
            val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
            var requestCount = 0
            val engine = MockEngine {
                requestCount += 1
                if (requestCount == 1) repo.setConsent(AnalyticsConsent.minimalConsent())
                respond(content = """{"accepted":1}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            val tokenStore = FakeTokenStore(initialToken = "abc123")
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
            val analytics = EmrgiAnalytics(apiClient, repo, tokenStore)

            repeat(51) { analytics.track("embit_app_open") }
            analytics.flush()

            assertEquals(1, requestCount, "the second (1-event) batch must be dropped once consent is revoked")
        }

    @Test
    fun `flush never throws when the consent source fails - it treats the failure as denied`() =
        runTest(UnconfinedTestDispatcher()) {
            val repo = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
            repo.failNextGetAnalyticsConsentWith(RuntimeException("consent source unavailable"))
            val (analytics, batchSizes) = buildAnalytics(analyticsRepository = repo)

            analytics.track("embit_app_open")
            analytics.flush() // must return normally, not throw

            assertTrue(batchSizes.isEmpty(), "expected the batch to be dropped, not sent")
        }

    @Test
    fun `flush sends nothing when the bearer is cleared while the consent lookup is suspended`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore(initialToken = "abc123")
            val batchSizes = mutableListOf<Int>()
            val engine = MockEngine { request ->
                val bodyText = (request.body as TextContent).text
                batchSizes.add(Regex("\"name\"").findAll(bodyText).count())
                respond(content = """{"accepted":1}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
            // Simulates a sign-out racing the (suspending) consent lookup: by the time it
            // resolves, the bearer that passed the pre-lookup check has been cleared.
            val repo = object : IAnalyticsRepository {
                override fun getAnalyticsConsent(): Flow<AnalyticsConsent> = flow {
                    tokenStore.clear()
                    emit(AnalyticsConsent.fullConsent())
                }

                override suspend fun updateAnalyticsConsent(consent: AnalyticsConsent): Result<Unit> =
                    Result.success(Unit)

                override suspend fun saveDailyHealthMetrics(date: String, metrics: Map<String, Any>): Result<Unit> =
                    Result.success(Unit)

                override suspend fun saveDeviceProfile(deviceId: String, profile: Map<String, Any>): Result<Unit> =
                    Result.success(Unit)

                override suspend fun contributeToGlobalStats(date: String, stats: Map<String, Any>): Result<Unit> =
                    Result.success(Unit)
            }
            val analytics = EmrgiAnalytics(apiClient, repo, tokenStore)

            analytics.track("embit_app_open")
            analytics.flush()

            assertTrue(batchSizes.isEmpty(), "expected zero requests once the bearer was cleared mid-lookup")
        }

    @Test
    fun `flush stops sending further batches once one comes back 401`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine {
            requestCount += 1
            respond(content = "", status = HttpStatusCode.Unauthorized)
        }
        val tokenStore = FakeTokenStore(initialToken = "abc123")
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
        val analytics = EmrgiAnalytics(apiClient, FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent()), tokenStore)

        repeat(51) { analytics.track("embit_app_open") }
        analytics.flush()

        assertEquals(1, requestCount, "a 401 on the first batch must stop the flush instead of sending the second")
    }
}
