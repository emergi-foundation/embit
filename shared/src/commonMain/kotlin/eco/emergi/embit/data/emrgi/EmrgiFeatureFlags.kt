package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class FlagsResponse(val flags: Map<String, Boolean> = emptyMap())

/**
 * emrgi feature flags (`GET /api/v1/me/flags`, EMBIT-B8), cached for [CACHE_TTL] so repeated
 * [isEnabled] calls cost at most one request per window. A slug missing from the response, a
 * failed/errored request, or no emrgi bearer token (not signed in / local-only mode) all
 * default to `false` rather than throwing or blocking a feature check.
 */
class EmrgiFeatureFlags(
    private val apiClient: EmrgiApiClient,
    private val tokenStore: TokenStore,
    private val clock: Clock = Clock.System
) {
    private val mutex = Mutex()
    private var cachedFlags: Map<String, Boolean> = emptyMap()
    private var cachedAt: Instant? = null

    suspend fun isEnabled(slug: String): Boolean = currentFlags()[slug] ?: false

    private suspend fun currentFlags(): Map<String, Boolean> = mutex.withLock {
        val cacheIsFresh = cachedAt?.let { clock.now() - it < CACHE_TTL } ?: false
        if (cacheIsFresh) return@withLock cachedFlags
        if (tokenStore.getToken() == null) return@withLock emptyMap()

        when (val result = apiClient.get<FlagsResponse>("/api/v1/me/flags")) {
            is EmrgiResult.Success -> {
                cachedFlags = result.data.flags
                cachedAt = clock.now()
                cachedFlags
            }
            is EmrgiResult.Failure -> emptyMap()
        }
    }

    companion object {
        val CACHE_TTL = 15.minutes
    }
}
