package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class FlagsResponse(val flags: Map<String, Boolean> = emptyMap())

/**
 * `embit_*` feature flags from `GET /api/v1/me/flags` (card EMBIT-B8), cached for [ttl] so two
 * [isEnabled] calls within that window cost a single request. A failed fetch (network error,
 * local-only mode with no bearer, server error) leaves any existing cache untouched and never
 * marks it fresh, so [isEnabled] defaults to false for a slug that has never been successfully
 * fetched, and a later call retries instead of being stuck on a failure for the full [ttl]. The
 * cache is keyed to [TokenStore]'s current bearer: a bearer change (sign-out, or a different
 * user signing in within the same [ttl] window) drops the cache for whoever held it before,
 * rather than serving one user's flags to the next.
 */
class EmrgiFeatureFlags(
    private val apiClient: EmrgiApiClient,
    private val tokenStore: TokenStore,
    private val clock: Clock = Clock.System,
    private val ttl: Duration = 15.minutes
) {
    private val mutex = Mutex()
    private var cachedFlags: Map<String, Boolean> = emptyMap()
    private var cachedAt: Instant? = null
    private var cachedForToken: String? = null

    suspend fun isEnabled(slug: String): Boolean {
        refreshIfStale()
        return cachedFlags[slug] ?: false
    }

    private suspend fun refreshIfStale() = mutex.withLock {
        val currentToken = tokenStore.getToken()
        if (currentToken != cachedForToken) {
            cachedFlags = emptyMap()
            cachedAt = null
            cachedForToken = currentToken
        }

        val now = clock.now()
        val isStale = cachedAt == null || (now - cachedAt!!) >= ttl
        if (!isStale) return@withLock

        when (val result = apiClient.get<FlagsResponse>("/api/v1/me/flags")) {
            is EmrgiResult.Success -> {
                cachedFlags = result.data.flags
                cachedAt = now
            }
            is EmrgiResult.Failure -> Unit
        }
    }

    companion object {
        // Seeded embit_* flags (plan appendix: alembic migration seeding these, enabled=false).
        const val SYNC_V1 = "embit_sync_v1"
        const val PUSH_V1 = "embit_push_v1"
        const val VPP_V1 = "embit_vpp_v1"
        const val FIREBASE_LOGIN_V1 = "firebase_login_v1"
    }
}
