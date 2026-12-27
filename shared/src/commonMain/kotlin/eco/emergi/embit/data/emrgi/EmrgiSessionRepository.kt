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
 *
 * ### Restore order (EMBIT-A18)
 * On process start, whatever already holds a [TokenStore] bearer from a previous session
 * (`AppStateManager`'s automatic sync, [AuthViewModel][eco.emergi.embit.presentation.AuthViewModel])
 * must follow this exact order, via [restoreSession]:
 *
 * 1. **Bearer** - read from [TokenStore]. No bearer means no network call at all: report
 *    [AuthState.Unauthenticated] immediately.
 * 2. **`GET /api/v1/me`** - validate that bearer against the backend rather than trusting it
 *    blindly. A 200 confirms it ([AuthState.SignedIn]); a 401 means it was revoked/expired
 *    (clears it, [AuthState.Unauthenticated]); a network error or any other 5xx is transient
 *    and leaves the bearer untouched, reported as `null` rather than guessed at.
 * 3. **Firebase exchange** - only ever attempted for a Firebase user with *no* bearer to
 *    restore in step 1, or one this step rejected outright (401). A transient failure in step
 *    2 (`null`) must never fall through to a fresh exchange of the still-persisted Firebase
 *    user: the caller keeps the bearer and surfaces a "signed in, but unverified" state
 *    instead (e.g. [AuthState.SignedInUnverified] in `AuthViewModel`) until a later check
 *    resolves it one way or the other. This is also why `AppStateManager`'s automatic sync
 *    must gate its very first run per process on this step succeeding: a revoked/expired
 *    bearer must never be trusted enough to upload readings before step 2 has rejected it.
 *
 * [restoreSession] alone cannot tell step 3's two "no bearer to restore" cases apart: a bearer
 * that never existed and one step 2 just rejected both surface as [AuthState.Unauthenticated].
 * That distinction matters to `AuthViewModel`: a 401 triggers an async Firebase sign-out
 * elsewhere, and Firebase may still report the same uid as authenticated for a moment
 * afterward, which must not mint a fresh bearer out from under that sign-out in flight; a
 * Firebase user with no bearer at all, though, genuinely needs its very first exchange to run.
 * [restoreSessionOutcome] exposes that distinction via [RestoreOutcome] for callers that need it
 * (EMBIT-A18 round 5 item 2); [restoreSession] itself is a thin projection of it, kept for
 * callers (`AppStateManager`) that only care about the resulting [AuthState].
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
     * Called once when the app (re)starts: if [tokenStore] already holds a bearer from a
     * previous session, validates it against `GET /api/v1/me` rather than trusting it
     * blindly. Returns [AuthState.Unauthenticated] immediately, without touching the network,
     * when there is no stored bearer to restore. A 401 is handled by [EmrgiApiClient] itself
     * (clears the token, fires `SignedOutSignal`); this just reports the resulting state. Any
     * other failure (e.g. a network error) returns null so the caller leaves its current
     * (not-yet-determined) state alone instead of guessing that the user signed out.
     *
     * A thin projection of [restoreSessionOutcome] onto [AuthState] for callers that don't need
     * to tell "no bearer" and "bearer rejected" apart - both surface here as
     * [AuthState.Unauthenticated].
     */
    suspend fun restoreSession(): AuthState? = when (restoreSessionOutcome()) {
        RestoreOutcome.NoBearer, RestoreOutcome.Rejected -> AuthState.Unauthenticated
        RestoreOutcome.Validated -> AuthState.SignedIn
        RestoreOutcome.TransientFailure -> null
    }

    /**
     * Same validation as [restoreSession], as a [RestoreOutcome] that distinguishes "no bearer
     * was ever stored" ([RestoreOutcome.NoBearer]) from "a stored bearer was rejected outright"
     * ([RestoreOutcome.Rejected]) - both map to [AuthState.Unauthenticated] in [restoreSession],
     * but `AuthViewModel` needs the distinction (EMBIT-A18 round 5 item 2; see this class's KDoc).
     */
    suspend fun restoreSessionOutcome(): RestoreOutcome {
        if (tokenStore.getToken() == null) return RestoreOutcome.NoBearer
        return when (val result = apiClient.get<MeResponse>("/api/v1/me")) {
            is EmrgiResult.Success -> RestoreOutcome.Validated
            is EmrgiResult.Failure -> if (result.error is EmrgiApiError.Unauthorized) {
                RestoreOutcome.Rejected
            } else {
                RestoreOutcome.TransientFailure
            }
        }
    }

    /** See [restoreSessionOutcome]. */
    sealed class RestoreOutcome {
        /** No bearer was stored at all; `GET /api/v1/me` was never called. */
        data object NoBearer : RestoreOutcome()

        /** The stored bearer was confirmed valid by `GET /api/v1/me`. */
        data object Validated : RestoreOutcome()

        /** The stored bearer was rejected (401) and has already been cleared. */
        data object Rejected : RestoreOutcome()

        /** A network error or non-401 failure; the stored bearer was left untouched. */
        data object TransientFailure : RestoreOutcome()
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
