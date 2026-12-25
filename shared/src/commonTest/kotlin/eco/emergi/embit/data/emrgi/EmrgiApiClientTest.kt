package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class Ping(val ok: Boolean)

@OptIn(ExperimentalCoroutinesApi::class)
class EmrgiApiClientTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    private fun buildClient(
        engine: HttpClientEngine,
        tokenStore: TokenStore = FakeTokenStore(),
        signedOutSignal: SignedOutSignal = DefaultSignedOutSignal()
    ) = EmrgiApiClient(
        engine = engine,
        apiConfig = ApiConfig(baseUrl = "https://example.test"),
        tokenStore = tokenStore,
        signedOutSignal = signedOutSignal
    )

    @Test
    fun `sends the Authorization Bearer header taken from TokenStore`() = runTest(UnconfinedTestDispatcher()) {
        var capturedAuthHeader: String? = "unset"
        val engine = MockEngine { request ->
            capturedAuthHeader = request.headers[HttpHeaders.Authorization]
            respond(content = """{"ok":true}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val client = buildClient(engine, FakeTokenStore(initialToken = "abc123"))

        client.get<Ping>("/me")

        assertEquals("Bearer abc123", capturedAuthHeader)
    }

    @Test
    fun `the first request already carries the Authorization header, with no 401 challenge round trip`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            var capturedAuthHeader: String? = "unset"
            val engine = MockEngine { request ->
                requestCount += 1
                capturedAuthHeader = request.headers[HttpHeaders.Authorization]
                respond(content = """{"ok":true}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            val client = buildClient(engine, FakeTokenStore(initialToken = "abc123"))

            client.get<Ping>("/me")

            assertEquals(1, requestCount, "expected a single preemptive request, not a 401-challenge retry")
            assertEquals("Bearer abc123", capturedAuthHeader)
        }

    @Test
    fun `401 clears the token and fires the signed-out signal`() = runTest {
        // The MockEngine request/response dance hops onto a real background dispatcher
        // (it is not virtual-time-controlled), so the signal is observed via a Deferred
        // (safe cross-thread handoff) rather than a plain mutable list.
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }
        val tokenStore = FakeTokenStore(initialToken = "abc123")
        val signal = DefaultSignedOutSignal()
        val client = buildClient(engine, tokenStore, signal)

        val signalReceived = async { signal.events.first() }
        yield() // let the collector above register before the 401 is triggered

        val result = client.get<Ping>("/me") as EmrgiResult.Failure

        assertEquals(EmrgiApiError.Unauthorized, result.error)
        assertNull(tokenStore.getToken())
        signalReceived.await()
    }

    @Test
    fun `bearer cache tracks TokenStore saves and clears without staleness`() = runTest(UnconfinedTestDispatcher()) {
        val authHeaders = mutableListOf<String?>()
        val engine = MockEngine { request ->
            authHeaders.add(request.headers[HttpHeaders.Authorization])
            respond(content = """{"ok":true}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val tokenStore = FakeTokenStore()
        val client = buildClient(engine, tokenStore)

        tokenStore.saveToken("A")
        client.get<Ping>("/x")

        tokenStore.saveToken("B")
        client.get<Ping>("/x")

        tokenStore.clear()
        client.get<Ping>("/x")

        assertEquals(listOf("Bearer A", "Bearer B", null), authHeaders)
    }

    @Test
    fun `429 maps to RateLimited with retryAfterSeconds from the header`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine {
            respond(
                content = "",
                status = HttpStatusCode.TooManyRequests,
                headers = headersOf(HttpHeaders.RetryAfter, listOf("42"))
            )
        }
        val result = buildClient(engine).get<Ping>("/x") as EmrgiResult.Failure

        assertEquals(EmrgiApiError.RateLimited(42), result.error)
    }

    @Test
    fun `413 maps to PayloadTooLarge`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.PayloadTooLarge) }
        val result = buildClient(engine).get<Ping>("/x") as EmrgiResult.Failure

        assertEquals(EmrgiApiError.PayloadTooLarge, result.error)
    }

    @Test
    fun `409 maps to Conflict carrying the response body`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = "already exists", status = HttpStatusCode.Conflict) }
        val result = buildClient(engine).get<Ping>("/x") as EmrgiResult.Failure

        assertEquals(EmrgiApiError.Conflict("already exists"), result.error)
    }

    @Test
    fun `404 on a flag-gated route maps to FeatureOff`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.NotFound) }
        val result = buildClient(engine).get<Ping>("/api/v1/devices/1/readings", flagGated = true) as EmrgiResult.Failure

        assertEquals(EmrgiApiError.FeatureOff, result.error)
    }

    @Test
    fun `404 on an ordinary route maps to NotFound`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.NotFound) }
        val result = buildClient(engine).get<Ping>("/api/v1/devices/unknown-id", flagGated = false) as EmrgiResult.Failure

        assertEquals(EmrgiApiError.NotFound, result.error)
    }

    @Test
    fun `server errors map to Server with the status code`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.InternalServerError) }
        val result = buildClient(engine).get<Ping>("/x") as EmrgiResult.Failure

        assertEquals(EmrgiApiError.Server(500), result.error)
    }

    @Test
    fun `network failures map to Network, not a crash`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { throw IllegalStateException("connection refused") }
        val result = buildClient(engine).get<Ping>("/x") as EmrgiResult.Failure

        assertTrue(result.error is EmrgiApiError.Network)
    }

    @Test
    fun `cancellation is rethrown, not wrapped as Network`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { throw CancellationException("cancelled") }
        val client = buildClient(engine)

        assertFailsWith<CancellationException> {
            client.get<Ping>("/x")
        }
    }

    @Test
    fun `a failing bodyAsText on a 409 maps to Network, not an escaped exception`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine {
            val brokenBody = ByteChannel().apply { cancel(IllegalStateException("stream broke")) }
            respond(content = brokenBody, status = HttpStatusCode.Conflict)
        }
        val result = buildClient(engine).get<Ping>("/x") as EmrgiResult.Failure

        assertTrue(result.error is EmrgiApiError.Network)
    }
}
