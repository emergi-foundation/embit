package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
}
