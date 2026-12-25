package eco.emergi.embit.domain.usecases.vpp

import eco.emergi.embit.data.emrgi.EmrgiApiClient
import eco.emergi.embit.data.emrgi.EmrgiFeatureFlags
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Each assertion re-collects [ObserveVppNavVisibleUseCase] with `.first()` rather than
 * sharing one long-lived collector: [eco.emergi.embit.platform.TokenStore.tokenFlow] is a
 * StateFlow, so a fresh collection always reflects [tokenStore]'s *current* value, letting a
 * test drive token changes and assert the resulting value step by step without racing a
 * background collector.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveVppNavVisibleUseCaseTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    @Test
    fun `signing in with the flag on reveals the VPP nav item, signing out hides it again`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine {
                respond(content = """{"flags":{"embit_vpp_v1":true}}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            val tokenStore = FakeTokenStore(initialToken = null)
            val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
            val useCase = ObserveVppNavVisibleUseCase(tokenStore, EmrgiFeatureFlags(apiClient, tokenStore))

            assertEquals(false, useCase().first(), "signed out: never even calls the flags endpoint")

            tokenStore.saveToken("abc123")
            assertEquals(true, useCase().first(), "signed in with embit_vpp_v1 on: nav item appears")

            tokenStore.clear()
            assertEquals(false, useCase().first(), "signed out again: nav item disappears")
        }

    @Test
    fun `signing in with the flag off keeps the VPP nav item hidden`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine {
            respond(content = """{"flags":{}}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val tokenStore = FakeTokenStore(initialToken = null)
        val apiClient = EmrgiApiClient(engine, ApiConfig("https://example.test"), tokenStore, DefaultSignedOutSignal())
        val useCase = ObserveVppNavVisibleUseCase(tokenStore, EmrgiFeatureFlags(apiClient, tokenStore))

        assertEquals(false, useCase().first())

        tokenStore.saveToken("abc123")
        assertEquals(false, useCase().first())
    }
}
