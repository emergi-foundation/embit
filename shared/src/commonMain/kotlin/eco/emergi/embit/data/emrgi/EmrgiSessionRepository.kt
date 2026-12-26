package eco.emergi.embit.data.emrgi

import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.platform.TokenStore
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val DEFAULT_JOIN_URL = "https://www.emrgi.coop/join"

@Serializable
internal data class ExchangeRequest(
    @SerialName("id_token") val idToken: String,
    val kind: String,
    @SerialName("device_key") val deviceKey: String
)

@Serializable
internal data class ExchangeResponse(
    val token: String,
    @SerialName("expires_at") val expiresAt: String? = null
)

@Serializable
internal data class ForbiddenBody(
    val detail: String? = null,
    @SerialName("join_url") val joinUrl: String? = null
)

/** Only used to confirm a 200; its fields are never read, so any real `/api/v1/me` shape decodes fine. */
@Serializable
internal data class MeResponse(val id: String? = null)

/**
 * Exchanges a Firebase ID token for an emrgi bearer session (`POST /auth/firebase/exchange`,
 * card EMBIT-B14). A 200 stores the bearer in [TokenStore] and returns [AuthState.SignedIn];
 * a 403 (not an emrgi member) stores no token and returns [AuthState.NotAMember] with the
 * join link from the response body; any later 401 on another call is handled by
 * [EmrgiApiClient] itself, which clears the token and fires `SignedOutSignal`.
 */
class EmrgiSessionRepository(
    private val apiClient: EmrgiApiClient,
    private val tokenStore: TokenStore,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    suspend fun exchange(idToken: String, deviceKey: String): AuthState {
        val result = apiClient.post<ExchangeResponse, ExchangeRequest>(
            path = "/auth/firebase/exchange",
            body = ExchangeRequest(idToken = idToken, kind = "mobile", deviceKey = deviceKey)
        )
        return when (result) {
            is EmrgiResult.Success -> {
                tokenStore.saveToken(result.data.token)
                AuthState.SignedIn
            }
            is EmrgiResult.Failure -> {
                // A 403 means membership was checked and denied; any bearer left over from a
                // previous session (e.g. membership was since revoked) is no longer valid either.
                if (result.error is EmrgiApiError.Forbidden) clearSession()
                mapFailure(result.error)
            }
        }
    }

    /**
     * Called once when the app (re)starts to decide whether a persisted session is still good,
     * in a strict order that the caller ([eco.emergi.embit.presentation.AuthViewModel]) must
     * preserve: (1) is there a bearer in [tokenStore] at all; (2) if so, confirm it against the
     * backend via `GET /api/v1/me` instead of trusting it blindly; only once that has
     * answered - never before - may the caller fall through to re-exchanging a persisted
     * Firebase ID token via `POST /auth/firebase/exchange`. This bearer-then-`/me`-then-exchange
     * order is what stops a revoked/expired bearer from being treated as good enough to start an
     * automatic sync (or anything else) before the backend has actually had a chance to reject
     * it (EMBIT-A2, residuals in EMBIT-A18).
     *
     * Returns [AuthState.Unauthenticated] immediately, without touching the network, when there
     * is no stored bearer to restore - at that point the caller's persisted Firebase user (if
     * any) is free to be exchanged. A 401 on `/api/v1/me` is handled by [EmrgiApiClient] itself
     * (clears the token, fires `SignedOutSignal`); this just reports the resulting
     * [AuthState.Unauthenticated], which likewise frees the caller to exchange, since the stale
     * bearer is already gone. Any other failure (e.g. a network error or a 5xx) returns null
     * instead: the bearer is left untouched (never cleared), and the caller must leave its
     * current state alone *and* still refrain from re-exchanging - a transient failure here is
     * not evidence the user signed out, only that this check is inconclusive for now.
     */
    suspend fun restoreSession(): AuthState? {
        if (tokenStore.getToken() == null) return AuthState.Unauthenticated
        return when (val result = apiClient.get<MeResponse>("/api/v1/me")) {
            is EmrgiResult.Success -> AuthState.SignedIn
            is EmrgiResult.Failure -> if (result.error is EmrgiApiError.Unauthorized) {
                AuthState.Unauthenticated
            } else {
                null
            }
        }
    }

    /**
     * Clears any stored emrgi bearer and invalidates the Ktor client's cached bearer
     * immediately, instead of waiting for the next request to notice the token changed.
     * Used by sign-out and local-only mode, neither of which should leave a stale session
     * behind; never makes an HTTP request itself.
     */
    suspend fun clearSession() {
        tokenStore.clear()
        apiClient.syncBearerCacheWithTokenStore()
    }

    private fun mapFailure(error: EmrgiApiError): AuthState = when (error) {
        is EmrgiApiError.Forbidden -> AuthState.NotAMember(joinUrlFrom(error.body))
        is EmrgiApiError.Unauthorized -> AuthState.Unauthenticated
        else -> AuthState.Error(message = "Could not sign in to emrgi", code = null)
    }

    private fun joinUrlFrom(body: String): String =
        runCatching { json.decodeFromString(ForbiddenBody.serializer(), body).joinUrl }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_JOIN_URL
}
