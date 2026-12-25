package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.auth.Auth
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
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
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

    @PublishedApi
    internal suspend inline fun <reified T> handle(crossinline block: suspend () -> HttpResponse): Result<T> {
        return try {
            val response = block()
            if (response.status.isSuccess()) {
                Result.success(response.body<T>())
            } else {
                Result.failure(mapError(response))
            }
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
            404 -> EmrgiApiError.FeatureOff
            409 -> EmrgiApiError.Conflict(response.bodyAsText())
            413 -> EmrgiApiError.PayloadTooLarge
            429 -> EmrgiApiError.RateLimited(
                response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()
            )
            else -> EmrgiApiError.Server(response.status.value, response.bodyAsText())
        }
    }
}
