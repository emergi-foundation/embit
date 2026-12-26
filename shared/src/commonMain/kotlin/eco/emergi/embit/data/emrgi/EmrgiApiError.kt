package eco.emergi.embit.data.emrgi

/**
 * Error mapping for emrgi backend responses, surfaced by [EmrgiApiClient] instead of raw
 * HTTP status codes / exceptions.
 */
sealed class EmrgiApiError {
    data object Unauthorized : EmrgiApiError()
    data class RateLimited(val retryAfterSeconds: Int?) : EmrgiApiError()

    /** 404 on a route gated behind a feature flag that is currently off. */
    data object FeatureOff : EmrgiApiError()

    /** 404 on an ordinary resource lookup (e.g. unknown device id). */
    data object NotFound : EmrgiApiError()
    data object PayloadTooLarge : EmrgiApiError()
    data class Conflict(val body: String) : EmrgiApiError()

    /** 403, e.g. a Firebase-authenticated user who is not an emrgi member yet. */
    data class Forbidden(val body: String) : EmrgiApiError()
    data class Server(val statusCode: Int) : EmrgiApiError()
    data class Network(val cause: Throwable) : EmrgiApiError()
}

sealed class EmrgiResult<out T> {
    data class Success<T>(val data: T) : EmrgiResult<T>()
    data class Failure(val error: EmrgiApiError) : EmrgiResult<Nothing>()
}
