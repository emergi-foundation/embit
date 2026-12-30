package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.authProviders
import io.ktor.client.plugins.auth.providers.BearerAuthProvider
import io.ktor.client.plugins.auth.providers.BearerTokens
import io.ktor.client.plugins.auth.providers.bearer
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * Ktor 3 client for the emrgi backend. Maps HTTP responses into [EmrgiResult] /
 * [EmrgiApiError] instead of leaking raw status codes or Ktor exceptions, clears the
 * bearer token and fires [SignedOutSignal] on 401, and keeps the Auth plugin's cached
 * token in sync with [TokenStore] so a save/clear is reflected on the very next request.
 */
class EmrgiApiClient(
    engine: HttpClientEngine,
    apiConfig: ApiConfig,
    @PublishedApi internal val tokenStore: TokenStore,
    @PublishedApi internal val signedOutSignal: SignedOutSignal
) {
    private var lastSyncedToken: String? = tokenStore.tokenFlow.value
    private val syncMutex = Mutex()

    val httpClient: HttpClient = HttpClient(engine) {
        expectSuccess = false
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(Auth) {
            bearer {
                loadTokens { tokenStore.getToken()?.let { BearerTokens(it, it) } }
                // All requests target the emrgi backend (see defaultRequest below), so the
                // Authorization header is always sent preemptively instead of waiting for a
                // 401 challenge, saving a round trip on every authenticated call.
                sendWithoutRequest { true }
            }
        }
        defaultRequest {
            url(apiConfig.baseUrl)
        }
    }

    suspend inline fun <reified T> get(path: String, flagGated: Boolean = false): EmrgiResult<T> =
        request(flagGated) { httpClient.get(path) }

    /**
     * [B] is reified separately from [T] (rather than the body being typed `Any?`) so Ktor's own
     * reified `setBody` captures the request body's concrete serializable type. A body typed
     * `Any?` at this call site would make Ktor serialize against `Any`, which kotlinx.serialization
     * cannot do without polymorphic registration - it would fail at runtime for every real caller.
     */
    suspend inline fun <reified T, reified B> post(path: String, body: B? = null, flagGated: Boolean = false): EmrgiResult<T> =
        request(flagGated) {
            httpClient.post(path) {
                contentType(ContentType.Application.Json)
                if (body != null) setBody(body)
            }
        }

    suspend inline fun <reified T, reified B> put(path: String, body: B, flagGated: Boolean = false): EmrgiResult<T> =
        request(flagGated) {
            httpClient.put(path) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    suspend inline fun <reified T> delete(path: String, flagGated: Boolean = false): EmrgiResult<T> =
        request(flagGated) { httpClient.delete(path) }

    suspend inline fun <reified T, reified B> patch(path: String, body: B, flagGated: Boolean = false): EmrgiResult<T> =
        request(flagGated) {
            httpClient.patch(path) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    /**
     * Everything that can fail on a live response — not just sending the request but also
     * reading an error body ([errorFor]'s `bodyAsText()`) or decoding a success body
     * (`response.body<T>()`) — is covered by this one try/catch, so a failure at any of those
     * points maps to [EmrgiApiError.Network] instead of escaping as a raw exception.
     * [CancellationException] always propagates to keep structured concurrency intact.
     */
    suspend inline fun <reified T> request(
        flagGated: Boolean,
        crossinline call: suspend () -> HttpResponse
    ): EmrgiResult<T> = try {
        syncBearerCacheWithTokenStore()
        mapResponse(call(), flagGated)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        EmrgiResult.Failure(EmrgiApiError.Network(e))
    }

    suspend inline fun <reified T> mapResponse(response: HttpResponse, flagGated: Boolean): EmrgiResult<T> {
        if (response.status == HttpStatusCode.Unauthorized) {
            tokenStore.clear()
            signedOutSignal.emit()
            return EmrgiResult.Failure(EmrgiApiError.Unauthorized)
        }
        errorFor(response, flagGated)?.let { return EmrgiResult.Failure(it) }
        return EmrgiResult.Success(response.body<T>())
    }

    suspend fun errorFor(response: HttpResponse, flagGated: Boolean): EmrgiApiError? = when (response.status.value) {
        in 200..299 -> null
        403 -> EmrgiApiError.Forbidden(response.bodyAsText())
        404 -> if (flagGated) EmrgiApiError.FeatureOff else EmrgiApiError.NotFound
        409 -> EmrgiApiError.Conflict(response.bodyAsText())
        413 -> EmrgiApiError.PayloadTooLarge
        429 -> EmrgiApiError.RateLimited(response.headers["Retry-After"]?.toIntOrNull())
        else -> EmrgiApiError.Server(response.status.value)
    }

    /**
     * Ktor's bearer provider caches the token loaded by `loadTokens` until [BearerAuthProvider.clearToken]
     * is called. [TokenStore] changes are detected here (on the calling coroutine, right before
     * the request is sent) rather than via a background collector, so there is no race between a
     * save/clear and the next request picking up the new value. Guarded by [syncMutex] so two
     * concurrent requests straddling a token change always agree on [lastSyncedToken] and never
     * leave the bearer cache holding a token that is no longer current.
     */
    suspend fun syncBearerCacheWithTokenStore() = syncMutex.withLock {
        val current = tokenStore.tokenFlow.value
        if (current != lastSyncedToken) {
            httpClient.authProviders.filterIsInstance<BearerAuthProvider>().forEach { it.clearToken() }
            lastSyncedToken = current
        }
    }

    fun close() = httpClient.close()
}
