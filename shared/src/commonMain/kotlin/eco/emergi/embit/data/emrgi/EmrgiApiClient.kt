package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.authProvider
import io.ktor.client.plugins.auth.providers.BearerAuthProvider
import io.ktor.client.plugins.auth.providers.BearerTokens
import io.ktor.client.plugins.auth.providers.bearer
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

/**
 * Ktor 3 HTTP client for the emrgi backend. Attaches the bearer token from [TokenStore] to
 * every request, clears it and fires [SignedOutSignal] on a 401, and maps non-2xx responses to
 * [EmrgiApiError].
 */
class EmrgiApiClient(
    apiConfig: ApiConfig,
    private val tokenStore: TokenStore,
    private val signedOutSignal: SignedOutSignal,
    engine: HttpClientEngine
) {
    @PublishedApi
    internal val baseUrl: String = apiConfig.baseUrl

    val httpClient: HttpClient = HttpClient(engine) {
        expectSuccess = false
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(Auth) {
            bearer {
                sendWithoutRequest { true }
                loadTokens {
                    tokenStore.getToken()?.let { BearerTokens(accessToken = it, refreshToken = "") }
                }
            }
        }
    }

    suspend inline fun <reified T> get(path: String): Result<T> =
        handle { httpClient.get(resolve(path)) }

    suspend inline fun <reified T> post(path: String, body: Any? = null): Result<T> =
        handle { httpClient.post(resolve(path)) { applyBody(body) } }

    suspend inline fun <reified T> put(path: String, body: Any? = null): Result<T> =
        handle { httpClient.put(resolve(path)) { applyBody(body) } }

    suspend inline fun <reified T> delete(path: String): Result<T> =
        handle { httpClient.delete(resolve(path)) }

    @PublishedApi
    internal fun resolve(path: String): String = if (path.startsWith("http")) path else "$baseUrl$path"

    @PublishedApi
    internal fun HttpRequestBuilder.applyBody(body: Any?) {
        if (body != null) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
    }

    /**
     * The bearer Auth plugin caches the token it loaded for the life of the [HttpClient]. Clearing
     * it before every request forces a fresh read from [TokenStore], so a `saveToken`/`clear` that
     * happened since the last request is never missed in favor of a stale cached header.
     */
    @PublishedApi
    internal suspend fun invalidateCachedToken() {
        httpClient.authProvider<BearerAuthProvider>()?.clearToken()
    }

    @PublishedApi
    internal suspend inline fun <reified T> handle(crossinline block: suspend () -> HttpResponse): Result<T> {
        return try {
            invalidateCachedToken()
            val response = block()
            if (response.status.isSuccess()) {
                Result.success(response.body<T>())
            } else {
                Result.failure(mapError(response))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(EmrgiApiError.Network(e))
        }
    }

    @PublishedApi
    internal suspend fun mapError(response: HttpResponse): EmrgiApiError {
        return when (response.status.value) {
            401 -> {
                tokenStore.clear()
                signedOutSignal.emit()
                EmrgiApiError.Unauthorized
            }
            404 -> {
                if (isFlagGatedRoute(response.request.url.encodedPath)) {
                    EmrgiApiError.FeatureOff
                } else {
                    EmrgiApiError.NotFound
                }
            }
            409 -> EmrgiApiError.Conflict(response.bodyAsText())
            413 -> EmrgiApiError.PayloadTooLarge
            429 -> EmrgiApiError.RateLimited(
                response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()
            )
            else -> EmrgiApiError.Server(response.status.value, response.bodyAsText())
        }
    }

    companion object {
        /** Routes whose backend feature can be toggled off, surfacing as a 404 to mean "off" rather than "missing". */
        private val FLAG_GATED_ROUTES = listOf(
            Regex("""^/api/v1/devices/[^/]+/readings"""),
            Regex("""^/api/v1/vpp/"""),
            Regex("""^/api/v1/me/impact"""),
            Regex("""^/api/v1/me/points""")
        )

        @PublishedApi
        internal fun isFlagGatedRoute(path: String): Boolean =
            FLAG_GATED_ROUTES.any { it.containsMatchIn(path) }
    }
}
