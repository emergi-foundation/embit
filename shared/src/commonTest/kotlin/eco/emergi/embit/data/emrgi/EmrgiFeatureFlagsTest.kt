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
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
class EmrgiFeatureFlagsTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    private class FakeClock(var instant: Instant) : Clock {
        override fun now(): Instant = instant
    }

    private fun buildFlags(
        tokenStore: FakeTokenStore = FakeTokenStore(initialToken = "abc123"),
        clock: Clock = Clock.System,
        respond: () -> String = { """{"flags":{"embit_vpp_v1":true}}""" }
    ): Pair<EmrgiFeatureFlags, () -> Int> {
        var requestCount = 0
        val engine = MockEngine {
            requestCount += 1
            respond(content = respond(), status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = DefaultSignedOutSignal()
        )
        return EmrgiFeatureFlags(apiClient, tokenStore, clock) to { requestCount }
    }

    @Test
    fun `reading twice within the TTL costs a single request`() = runTest(UnconfinedTestDispatcher()) {
        val (flags, requestCount) = buildFlags()

        assertEquals(true, flags.isEnabled("embit_vpp_v1"))
        assertEquals(true, flags.isEnabled("embit_vpp_v1"))

        assertEquals(1, requestCount())
    }

    @Test
    fun `a slug past the TTL cache window triggers a fresh request`() = runTest(UnconfinedTestDispatcher()) {
        val clock = FakeClock(Instant.fromEpochMilliseconds(0))
        val (flags, requestCount) = buildFlags(clock = clock)

        flags.isEnabled("embit_vpp_v1")
        clock.instant = clock.instant + EmrgiFeatureFlags.CACHE_TTL + 1.seconds
        flags.isEnabled("embit_vpp_v1")

        assertEquals(2, requestCount())
    }

    @Test
    fun `an unknown slug defaults to false`() = runTest(UnconfinedTestDispatcher()) {
        val (flags, _) = buildFlags()

        assertFalse(flags.isEnabled("embit_unknown_flag"))
    }

    @Test
    fun `a server error defaults to false instead of throwing`() = runTest(UnconfinedTestDispatcher()) {
        val tokenStore = FakeTokenStore(initialToken = "abc123")
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.InternalServerError) }
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = DefaultSignedOutSignal()
        )
        val flags = EmrgiFeatureFlags(apiClient, tokenStore)

        assertFalse(flags.isEnabled("embit_vpp_v1"))
    }

    @Test
    fun `no bearer token (local-only mode) defaults to false without a request`() = runTest(UnconfinedTestDispatcher()) {
        val (flags, requestCount) = buildFlags(tokenStore = FakeTokenStore(initialToken = null))

        assertFalse(flags.isEnabled("embit_vpp_v1"))

        assertEquals(0, requestCount())
    }
}
