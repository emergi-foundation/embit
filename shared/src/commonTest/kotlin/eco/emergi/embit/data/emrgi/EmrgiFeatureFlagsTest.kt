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
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), FakeTokenStore(), DefaultSignedOutSignal())
        val flags = EmrgiFeatureFlags(apiClient, clock = FakeClock(Instant.fromEpochMilliseconds(0)))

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
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), FakeTokenStore(), DefaultSignedOutSignal())
        val clock = FakeClock(Instant.fromEpochMilliseconds(0))
        val flags = EmrgiFeatureFlags(apiClient, clock = clock, ttl = 15.minutes)

        assertTrue(flags.isEnabled("embit_vpp_v1"))
        clock.instant = clock.instant.plus(16.minutes)
        assertTrue(flags.isEnabled("embit_vpp_v1"))

        assertEquals(2, requestCount)
    }

    @Test
    fun `a slug never seen in a successful fetch defaults to false`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = """{"flags":{}}""", status = HttpStatusCode.OK, headers = jsonHeaders) }
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), FakeTokenStore(), DefaultSignedOutSignal())
        val flags = EmrgiFeatureFlags(apiClient)

        assertFalse(flags.isEnabled("embit_vpp_v1"))
    }

    @Test
    fun `a server error defaults isEnabled to false`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.InternalServerError) }
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), FakeTokenStore(), DefaultSignedOutSignal())
        val flags = EmrgiFeatureFlags(apiClient)

        assertFalse(flags.isEnabled("embit_vpp_v1"))
    }

    @Test
    fun `local-only mode (no bearer, backend rejects with 401) defaults isEnabled to false`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), FakeTokenStore(), DefaultSignedOutSignal())
            val flags = EmrgiFeatureFlags(apiClient)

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
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), FakeTokenStore(), DefaultSignedOutSignal())
            val flags = EmrgiFeatureFlags(apiClient)

            assertFalse(flags.isEnabled("embit_vpp_v1"))
            assertTrue(flags.isEnabled("embit_vpp_v1"))

            assertEquals(2, requestCount)
        }
}
