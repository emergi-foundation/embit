package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class EmrgiFeatureFlagsTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    /** A [Clock] whose [Clock.now] returns whatever [instant] currently holds, advanced manually by a test. */
    private class FakeClock(var instant: Instant) : Clock {
        override fun now(): Instant = instant
    }

    @Test
    fun `two reads within the TTL cost a single request`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine {
            requestCount += 1
            respond(content = """{"flags":{"embit_vpp_v1":true}}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val tokenStore = FakeTokenStore()
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
        val flags = EmrgiFeatureFlags(apiClient, tokenStore, clock = FakeClock(Instant.fromEpochMilliseconds(0)))

        assertTrue(flags.isEnabled("embit_vpp_v1"))
        assertTrue(flags.isEnabled("embit_vpp_v1"))

        assertEquals(1, requestCount)
    }

    @Test
    fun `a read after the TTL expires triggers a second request`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine {
            requestCount += 1
            respond(content = """{"flags":{"embit_vpp_v1":true}}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val tokenStore = FakeTokenStore()
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
        val clock = FakeClock(Instant.fromEpochMilliseconds(0))
        val flags = EmrgiFeatureFlags(apiClient, tokenStore, clock = clock, ttl = 15.minutes)

        assertTrue(flags.isEnabled("embit_vpp_v1"))
        clock.instant = clock.instant.plus(16.minutes)
        assertTrue(flags.isEnabled("embit_vpp_v1"))

        assertEquals(2, requestCount)
    }

    @Test
    fun `a slug never seen in a successful fetch defaults to false`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = """{"flags":{}}""", status = HttpStatusCode.OK, headers = jsonHeaders) }
        val tokenStore = FakeTokenStore()
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
        val flags = EmrgiFeatureFlags(apiClient, tokenStore)

        assertFalse(flags.isEnabled("embit_vpp_v1"))
    }

    @Test
    fun `a server error defaults isEnabled to false`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.InternalServerError) }
        val tokenStore = FakeTokenStore()
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
        val flags = EmrgiFeatureFlags(apiClient, tokenStore)

        assertFalse(flags.isEnabled("embit_vpp_v1"))
    }

    @Test
    fun `local-only mode (no bearer, backend rejects with 401) defaults isEnabled to false`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }
            val tokenStore = FakeTokenStore()
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
            val flags = EmrgiFeatureFlags(apiClient, tokenStore)

            assertFalse(flags.isEnabled("embit_vpp_v1"))
        }

    @Test
    fun `a failed fetch does not poison the cache for the full TTL - the next read retries`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            val engine = MockEngine {
                requestCount += 1
                if (requestCount == 1) {
                    respond(content = "", status = HttpStatusCode.InternalServerError)
                } else {
                    respond(content = """{"flags":{"embit_vpp_v1":true}}""", status = HttpStatusCode.OK, headers = jsonHeaders)
                }
            }
            val tokenStore = FakeTokenStore()
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
            val flags = EmrgiFeatureFlags(apiClient, tokenStore)

            assertFalse(flags.isEnabled("embit_vpp_v1"))
            assertTrue(flags.isEnabled("embit_vpp_v1"))

            assertEquals(2, requestCount)
        }

    @Test
    fun `a bearer change invalidates the cache - the next user's flags are fetched, not the previous user's`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            val engine = MockEngine { request ->
                requestCount += 1
                val body = if (request.headers["Authorization"] == "Bearer user-b-token") {
                    """{"flags":{"embit_vpp_v1":true}}"""
                } else {
                    """{"flags":{"embit_vpp_v1":false}}"""
                }
                respond(content = body, status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            val tokenStore = FakeTokenStore(initialToken = "user-a-token")
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
            val flags = EmrgiFeatureFlags(apiClient, tokenStore, ttl = 15.minutes)

            assertFalse(flags.isEnabled("embit_vpp_v1"), "user A caches embit_vpp_v1=false")
            assertEquals(1, requestCount)

            tokenStore.clear()
            tokenStore.saveToken("user-b-token")

            assertTrue(
                flags.isEnabled("embit_vpp_v1"),
                "user B signs in within the TTL: B's flags must be fetched, not A's served"
            )
            assertEquals(2, requestCount, "the bearer change must trigger a fresh fetch despite being within the TTL")
        }
}
