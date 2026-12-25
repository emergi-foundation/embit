package eco.emergi.embit.data.emrgi

/**
 * Errors surfaced by [EmrgiApiClient], mapped from HTTP status codes and transport failures.
 */
sealed class EmrgiApiError : Exception() {
    /** 401: the session was rejected; the token has already been cleared. */
    data object Unauthorized : EmrgiApiError()

    /** 429: too many requests; retry after this many seconds, if the server sent one. */
    data class RateLimited(val retryAfterSeconds: Long?) : EmrgiApiError()

    /** 404 on a feature-flagged route: the backend feature is off for this account. */
    data object FeatureOff : EmrgiApiError()

    /** 404 on a route that is not feature-flagged: the resource itself does not exist. */
    data object NotFound : EmrgiApiError()

    /** 413: the request body exceeded the backend's size limit. */
    data object PayloadTooLarge : EmrgiApiError()

    /** 409: a conflicting state on the server; carries the raw response body. */
    data class Conflict(val body: String) : EmrgiApiError()

    /** The request never reached the server (no connectivity, timeout, DNS, etc.). */
    data class Network(override val cause: Throwable) : EmrgiApiError()

    /** Any other non-2xx response. */
    data class Server(val statusCode: Int, val body: String?) : EmrgiApiError()
}
