package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

@Serializable
private data class ApiOk(val ok: Boolean = true)

private class FakeTokenStore(initialToken: String?) : TokenStore {
    private val _tokenFlow = MutableStateFlow(initialToken)
    override val tokenFlow: Flow<String?> = _tokenFlow

    var cleared = false
        private set

    override suspend fun getToken(): String? = _tokenFlow.value

    override suspend fun saveToken(token: String) {
        _tokenFlow.value = token
    }

    override suspend fun clear() {
        cleared = true
        _tokenFlow.value = null
    }
}

class EmrgiApiClientTest {

    private val apiConfig = ApiConfig(baseUrl = "https://test.emrgi.coop")

    @Test
    fun `attaches the bearer token from TokenStore to every request`() = runTest {
        val tokenStore = FakeTokenStore(initialToken = "abc123")
        var capturedAuthHeader: String? = null
        val engine = MockEngine { request ->
            capturedAuthHeader = request.headers[HttpHeaders.Authorization]
            respond(
                content = """{"ok":true}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = EmrgiApiClient(apiConfig, tokenStore, SignedOutSignal(), engine)

        val result = client.get<ApiOk>("/api/v1/me")

        assertTrue(result.isSuccess)
        assertEquals("Bearer abc123", capturedAuthHeader)
    }

    @Test
    fun `401 clears the token and fires the signed-out signal`() = runTest {
        val tokenStore = FakeTokenStore(initialToken = "expired-token")
        val signedOutSignal = SignedOutSignal()
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }
        val client = EmrgiApiClient(apiConfig, tokenStore, signedOutSignal, engine)

        val result = client.get<ApiOk>("/api/v1/me")

        assertIs<EmrgiApiError.Unauthorized>(result.exceptionOrNull())
        assertNull(tokenStore.getToken())
        assertTrue(tokenStore.cleared)
        assertTrue(signedOutSignal.signedOut.replayCache.isNotEmpty())
    }

    @Test
    fun `429 maps to RateLimited carrying the Retry-After header`() = runTest {
        val engine = MockEngine {
            respond(
                content = "",
                status = HttpStatusCode.TooManyRequests,
                headers = headersOf(HttpHeaders.RetryAfter, "30")
            )
        }
        val client = EmrgiApiClient(apiConfig, FakeTokenStore(null), SignedOutSignal(), engine)

        val result = client.get<ApiOk>("/api/v1/devices")

        val error = assertIs<EmrgiApiError.RateLimited>(result.exceptionOrNull())
        assertEquals(30L, error.retryAfterSeconds)
    }

    @Test
    fun `413 maps to PayloadTooLarge`() = runTest {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.PayloadTooLarge) }
        val client = EmrgiApiClient(apiConfig, FakeTokenStore(null), SignedOutSignal(), engine)

        val result = client.post<ApiOk>("/api/v1/devices/1/readings", body = ApiOk())

        assertIs<EmrgiApiError.PayloadTooLarge>(result.exceptionOrNull())
    }

    @Test
    fun `409 maps to Conflict carrying the response body`() = runTest {
        val engine = MockEngine { respond(content = "already-exists", status = HttpStatusCode.Conflict) }
        val client = EmrgiApiClient(apiConfig, FakeTokenStore(null), SignedOutSignal(), engine)

        val result = client.put<ApiOk>("/api/v1/me/app-settings", body = ApiOk())

        val error = assertIs<EmrgiApiError.Conflict>(result.exceptionOrNull())
        assertEquals("already-exists", error.body)
    }

    @Test
    fun `404 on a flagged route maps to FeatureOff`() = runTest {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.NotFound) }
        val client = EmrgiApiClient(apiConfig, FakeTokenStore("token"), SignedOutSignal(), engine)

        val result = client.get<ApiOk>("/api/v1/vpp/events")

        assertIs<EmrgiApiError.FeatureOff>(result.exceptionOrNull())
    }

    @Test
    fun `404 on an unflagged route maps to NotFound`() = runTest {
        val engine = MockEngine { respond(content = "", status = HttpStatusCode.NotFound) }
        val client = EmrgiApiClient(apiConfig, FakeTokenStore("token"), SignedOutSignal(), engine)

        val result = client.get<ApiOk>("/api/v1/devices/999")

        assertIs<EmrgiApiError.NotFound>(result.exceptionOrNull())
    }

    @Test
    fun `a cancelled call rethrows CancellationException instead of wrapping it`() = runTest {
        val engine = MockEngine { throw CancellationException("cancelled") }
        val client = EmrgiApiClient(apiConfig, FakeTokenStore(null), SignedOutSignal(), engine)

        try {
            client.get<ApiOk>("/api/v1/me")
            fail("expected CancellationException to propagate")
        } catch (e: CancellationException) {
            // expected: structured concurrency is intact
        }
    }

    @Test
    fun `token changes are never sent stale - save, save again, then clear`() = runTest {
        val tokenStore = FakeTokenStore(initialToken = null)
        var capturedAuthHeader: String? = null
        val engine = MockEngine { request ->
            capturedAuthHeader = request.headers[HttpHeaders.Authorization]
            respond(
                content = """{"ok":true}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = EmrgiApiClient(apiConfig, tokenStore, SignedOutSignal(), engine)

        tokenStore.saveToken("tokenA")
        client.get<ApiOk>("/api/v1/me")
        assertEquals("Bearer tokenA", capturedAuthHeader)

        tokenStore.saveToken("tokenB")
        client.get<ApiOk>("/api/v1/me")
        assertEquals("Bearer tokenB", capturedAuthHeader)

        tokenStore.clear()
        client.get<ApiOk>("/api/v1/me")
        assertNull(capturedAuthHeader)
    }
}
