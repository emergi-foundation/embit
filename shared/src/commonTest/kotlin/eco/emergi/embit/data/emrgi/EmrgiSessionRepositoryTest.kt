package eco.emergi.embit.data.emrgi

import eco.emergi.embit.domain.models.AuthState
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

@OptIn(ExperimentalCoroutinesApi::class)
class EmrgiSessionRepositoryTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    private fun buildRepo(
        engine: HttpClientEngine,
        tokenStore: TokenStore = FakeTokenStore(),
        signedOutSignal: SignedOutSignal = DefaultSignedOutSignal()
    ): Pair<EmrgiSessionRepository, EmrgiApiClient> {
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = signedOutSignal
        )
        return EmrgiSessionRepository(apiClient, tokenStore) to apiClient
    }

    @Test
    fun `exchange 200 stores the bearer token and returns SignedIn`() = runTest(UnconfinedTestDispatcher()) {
        val tokenStore = FakeTokenStore()
        val engine = MockEngine {
            respond(
                content = """{"token":"session-abc","expires_at":"2027-01-01T00:00:00Z"}""",
                status = HttpStatusCode.OK,
                headers = jsonHeaders
            )
        }
        val (repo, _) = buildRepo(engine, tokenStore)

        val state = repo.exchange(idToken = "firebase-id-token", deviceKey = "device-key-1")

        assertEquals(AuthState.SignedIn, state)
        assertEquals("session-abc", tokenStore.getToken())
    }

    @Test
    fun `exchange 403 returns NotAMember with the join URL and stores no token`() = runTest(UnconfinedTestDispatcher()) {
        val tokenStore = FakeTokenStore()
        val engine = MockEngine {
            respond(
                content = """{"detail":"not a member yet","join_url":"https://www.emrgi.coop/join"}""",
                status = HttpStatusCode.Forbidden,
                headers = jsonHeaders
            )
        }
        val (repo, _) = buildRepo(engine, tokenStore)

        val state = repo.exchange(idToken = "firebase-id-token", deviceKey = "device-key-1")

        assertEquals(AuthState.NotAMember("https://www.emrgi.coop/join"), state)
        assertNull(tokenStore.getToken())
    }

    @Test
    fun `exchange 403 with no join_url in the body falls back to the default join link`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore()
            val engine = MockEngine { respond(content = """{"detail":"not a member"}""", status = HttpStatusCode.Forbidden, headers = jsonHeaders) }
            val (repo, _) = buildRepo(engine, tokenStore)

            val state = repo.exchange(idToken = "firebase-id-token", deviceKey = "device-key-1")

            assertEquals(AuthState.NotAMember("https://www.emrgi.coop/join"), state)
            assertNull(tokenStore.getToken())
        }

    @Test
    fun `exchange 403 clears any previously stored bearer and invalidates the Ktor bearer cache`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore(initialToken = "old-bearer-from-a-previous-session")
            var capturedAuthHeader: String? = "unset"
            val engine = MockEngine { request ->
                if (request.url.encodedPath == "/auth/firebase/exchange") {
                    respond(
                        content = """{"detail":"not a member","join_url":"https://www.emrgi.coop/join"}""",
                        status = HttpStatusCode.Forbidden,
                        headers = jsonHeaders
                    )
                } else {
                    capturedAuthHeader = request.headers[HttpHeaders.Authorization]
                    respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
                }
            }
            val (repo, apiClient) = buildRepo(engine, tokenStore)

            val state = repo.exchange(idToken = "firebase-id-token", deviceKey = "device-key-1")

            assertEquals(AuthState.NotAMember("https://www.emrgi.coop/join"), state)
            assertNull(tokenStore.getToken())

            apiClient.get<MeResponse>("/api/v1/me")

            assertNull(
                capturedAuthHeader,
                "the next request after a 403 exchange must carry no Authorization header"
            )
        }

    @Test
    fun `a later 401 clears the stored bearer`() = runTest(UnconfinedTestDispatcher()) {
        val tokenStore = FakeTokenStore()
        var requestCount = 0
        val engine = MockEngine {
            requestCount += 1
            if (requestCount == 1) {
                respond(content = """{"token":"session-abc"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            } else {
                respond(content = "", status = HttpStatusCode.Unauthorized)
            }
        }
        val (repo, apiClient) = buildRepo(engine, tokenStore)

        val signedIn = repo.exchange(idToken = "firebase-id-token", deviceKey = "device-key-1")
        assertEquals(AuthState.SignedIn, signedIn)
        assertEquals("session-abc", tokenStore.getToken())

        apiClient.get<ExchangeResponse>("/api/v1/me")

        assertNull(tokenStore.getToken(), "a later 401 must clear the emrgi bearer (signed out)")
    }

    @Test
    fun `local-only mode makes no HTTP request`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { fail("no HTTP request should be made in local-only mode") }

        // Local-only mode never calls exchange(); merely wiring up the repository (as the app
        // does at startup regardless of sign-in state) must not touch the network.
        buildRepo(engine)
    }

    @Test
    fun `restoreSession with no stored bearer returns Unauthenticated without an HTTP request`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { fail("no HTTP request should be made when there is no stored bearer") }
            val (repo, _) = buildRepo(engine)

            assertEquals(AuthState.Unauthenticated, repo.restoreSession())
        }

    @Test
    fun `restoreSession with a stored bearer that GET slash me accepts returns SignedIn`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestedPath: String? = null
            val engine = MockEngine { request ->
                requestedPath = request.url.encodedPath
                respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            val tokenStore = FakeTokenStore(initialToken = "stored-bearer")
            val (repo, _) = buildRepo(engine, tokenStore)

            assertEquals(AuthState.SignedIn, repo.restoreSession())
            assertEquals("/api/v1/me", requestedPath)
            assertEquals("stored-bearer", tokenStore.getToken())
        }

    @Test
    fun `restoreSession with a stale stored bearer clears it and returns Unauthenticated`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }
            val tokenStore = FakeTokenStore(initialToken = "stale-bearer")
            val (repo, _) = buildRepo(engine, tokenStore)

            assertEquals(AuthState.Unauthenticated, repo.restoreSession())
            assertNull(tokenStore.getToken())
        }

    @Test
    fun `restoreSession with a 503 from GET slash me keeps the bearer and returns null`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { respond(content = "", status = HttpStatusCode.ServiceUnavailable) }
            val tokenStore = FakeTokenStore(initialToken = "stored-bearer")
            val (repo, _) = buildRepo(engine, tokenStore)

            assertNull(repo.restoreSession(), "a transient failure must not be reported as an authoritative outcome")
            assertEquals("stored-bearer", tokenStore.getToken(), "a transient failure must never clear the bearer")
        }

    @Test
    fun `restoreSession with a network error keeps the bearer and returns null`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { throw RuntimeException("connection reset") }
            val tokenStore = FakeTokenStore(initialToken = "stored-bearer")
            val (repo, _) = buildRepo(engine, tokenStore)

            assertNull(repo.restoreSession())
            assertEquals("stored-bearer", tokenStore.getToken())
        }

    @Test
    fun `restoreSessionOutcome distinguishes no stored bearer from a rejected one`() =
        runTest(UnconfinedTestDispatcher()) {
            val noBearerEngine = MockEngine { fail("no HTTP request should be made when there is no stored bearer") }
            val (noBearerRepo, _) = buildRepo(noBearerEngine)
            assertEquals(EmrgiSessionRepository.RestoreOutcome.NoBearer, noBearerRepo.restoreSessionOutcome())

            val rejectedEngine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }
            val tokenStore = FakeTokenStore(initialToken = "stale-bearer")
            val (rejectedRepo, _) = buildRepo(rejectedEngine, tokenStore)
            assertEquals(EmrgiSessionRepository.RestoreOutcome.Rejected, rejectedRepo.restoreSessionOutcome())
        }

    @Test
    fun `restoreSessionOutcome reports Validated and TransientFailure`() = runTest(UnconfinedTestDispatcher()) {
        val okEngine = MockEngine { respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders) }
        val (okRepo, _) = buildRepo(okEngine, FakeTokenStore(initialToken = "stored-bearer"))
        assertEquals(EmrgiSessionRepository.RestoreOutcome.Validated, okRepo.restoreSessionOutcome())

        val errorEngine = MockEngine { respond(content = "", status = HttpStatusCode.ServiceUnavailable) }
        val (errorRepo, _) = buildRepo(errorEngine, FakeTokenStore(initialToken = "stored-bearer"))
        assertEquals(EmrgiSessionRepository.RestoreOutcome.TransientFailure, errorRepo.restoreSessionOutcome())
    }

    @Test
    fun `clearSession clears the stored bearer without making an HTTP request`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { fail("clearSession must never make an HTTP request") }
        val tokenStore = FakeTokenStore(initialToken = "session-abc")
        val (repo, _) = buildRepo(engine, tokenStore)

        repo.clearSession()

        assertNull(tokenStore.getToken())
    }
}
