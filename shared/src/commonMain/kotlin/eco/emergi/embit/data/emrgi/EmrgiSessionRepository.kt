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
        val result = apiClient.post<ExchangeResponse>(
            path = "/auth/firebase/exchange",
            body = ExchangeRequest(idToken = idToken, kind = "mobile", deviceKey = deviceKey)
        )
        return when (result) {
            is EmrgiResult.Success -> {
                tokenStore.saveToken(result.data.token)
                AuthState.SignedIn
            }
            is EmrgiResult.Failure -> mapFailure(result.error)
        }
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
