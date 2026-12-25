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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
private data class Pong(val ok: Boolean)

/**
 * Exercises [EmrgiApiClient.syncBearerCacheWithTokenStore] under real thread concurrency
 * (Dispatchers.Default) rather than a virtual-time test dispatcher, so the [kotlinx.coroutines.sync.Mutex]
 * guard around the token-change check is actually contended. Lives in androidUnitTest, not
 * commonTest, because `Dispatchers.Default` has no real parallelism on the JS target.
 */
class EmrgiApiClientConcurrencyTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    @Test
    fun `two concurrent calls across a token save both carry the newly saved token`() = runBlocking(Dispatchers.Default) {
        val capturedHeaders = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val engine = MockEngine { request ->
            capturedHeaders.add(request.headers[HttpHeaders.Authorization])
            respond(content = """{"ok":true}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val tokenStore = FakeTokenStore(initialToken = "token-0")
        val client = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = DefaultSignedOutSignal()
        )
        client.get<Pong>("/warmup")

        repeat(50) { round ->
            capturedHeaders.clear()
            tokenStore.saveToken("token-${round + 1}")

            listOf(
                async { client.get<Pong>("/x") },
                async { client.get<Pong>("/x") }
            ).awaitAll()

            val expected = "Bearer token-${round + 1}"
            assertEquals(
                listOf(expected, expected),
                capturedHeaders.toList(),
                "round $round: both concurrent calls must carry the saved token, never a stale one"
            )
        }
    }
}
