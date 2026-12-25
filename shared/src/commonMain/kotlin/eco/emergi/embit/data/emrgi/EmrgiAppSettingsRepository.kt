package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.emrgi.dto.AppPreferencesDto
import eco.emergi.embit.data.emrgi.dto.AppSettingsDocument
import eco.emergi.embit.data.local.EmbitDatabase
import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EnergyProduct
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.UserPreferences
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val APP_SETTINGS_PATH = "/api/v1/me/app-settings"
private const val CACHE_KEY = "app_settings_cache"

/**
 * Backs [IUserPreferencesRepository] — plus the sync / VPP-participation / analytics-consent
 * slices of the same backend document, exposed as plain suspend functions for their own
 * repositories to call into — with `GET/PUT /api/v1/me/app-settings` (EMBIT-B6).
 *
 * The whole document (`{sync, preferences, vpp, analytics_consent, updated_at}`) is fetched and
 * written as one unit: the backend keys it by member and stamps it with `updated_at` for
 * optimistic concurrency. A stale PUT (another write landed first) comes back as 409; the retry
 * re-fetches the current server document and re-applies only the section this call edited on
 * top of it — the server wins for every section this call did not touch — then PUTs once more
 * with the fresh stamp.
 *
 * The last document (from a successful GET or PUT) is mirrored into [EmbitDatabase]'s
 * `SyncState` table under [CACHE_KEY], so reads never block on the network: a `Network` failure
 * (offline) falls back to it instead of failing the caller. When no bearer token is stored
 * ("local-only mode" — no emrgi session) every method serves and stores that cache alone and
 * never calls the API.
 */
class EmrgiAppSettingsRepository(
    private val apiClient: EmrgiApiClient,
    private val tokenStore: TokenStore,
    private val database: EmbitDatabase,
    private val authRepository: IAuthRepository
) : IUserPreferencesRepository {

    private val json = Json { ignoreUnknownKeys = true }
    private val syncState = database.syncStateQueries

    override suspend fun getUserPreferences(): Result<UserPreferences> =
        currentDocument().map { it.toUserPreferences() }

    override fun observeUserPreferences(): Flow<UserPreferences> = flow {
        emit(getUserPreferences().getOrElse { UserPreferences.default(currentUserId()) })
    }

    override suspend fun saveUserPreferences(preferences: UserPreferences): Result<Unit> =
        updateDocument { it.copy(preferences = AppPreferencesDto.from(preferences)) }.map { }

    override suspend fun updateLocation(location: String): Result<Unit> =
        updateDocument { it.copy(preferences = it.preferences.copy(location = location)) }.map { }

    override suspend fun updateEnergyProduct(energyProduct: EnergyProduct): Result<Unit> =
        updateDocument {
            it.copy(preferences = it.preferences.copy(energyProductType = energyProduct.type))
        }.map { }

    override suspend fun updateNotificationsEnabled(enabled: Boolean): Result<Unit> =
        updateDocument { it.copy(preferences = it.preferences.copy(notificationsEnabled = enabled)) }.map { }

    override suspend fun updateOptimalChargingEnabled(enabled: Boolean): Result<Unit> =
        updateDocument { it.copy(preferences = it.preferences.copy(optimalChargingEnabled = enabled)) }.map { }

    override suspend fun updateTheme(theme: String): Result<Unit> =
        updateDocument { it.copy(preferences = it.preferences.copy(theme = theme)) }.map { }

    override suspend fun updateHighContrastMode(enabled: Boolean): Result<Unit> =
        updateDocument { it.copy(preferences = it.preferences.copy(highContrastMode = enabled)) }.map { }

    /** Sync settings slice of the same app-settings document; backs [eco.emergi.embit.domain.repositories.ISyncRepository]. */
    suspend fun getSyncSettings(): Result<SyncSettings> = currentDocument().map { it.sync }

    suspend fun saveSyncSettings(settings: SyncSettings): Result<Unit> =
        updateDocument { it.copy(sync = settings) }.map { }

    /** VPP participation slice; backs [eco.emergi.embit.domain.repositories.IVppRepository]. */
    suspend fun getParticipationSettings(): Result<ParticipationSettings> = currentDocument().map { it.vpp }

    suspend fun saveParticipationSettings(settings: ParticipationSettings): Result<Unit> =
        updateDocument { it.copy(vpp = settings) }.map { }

    /** Analytics-consent slice; backs [eco.emergi.embit.domain.repositories.IAnalyticsRepository]. */
    suspend fun getAnalyticsConsent(): Result<AnalyticsConsent> = currentDocument().map { it.analyticsConsent }

    suspend fun saveAnalyticsConsent(consent: AnalyticsConsent): Result<Unit> =
        updateDocument { it.copy(analyticsConsent = consent) }.map { }

    private suspend fun AppSettingsDocument.toUserPreferences(): UserPreferences =
        preferences.toUserPreferences(
            userId = currentUserId(),
            vppParticipationEnabled = vpp.enabled,
            updatedAt = updatedAt
        )

    private suspend fun currentUserId(): String = authRepository.getCurrentUser()?.uid ?: ""

    /** True when there is no stored bearer token — "local-only mode": settings stay on-device only. */
    private suspend fun isLocalOnly(): Boolean = tokenStore.getToken() == null

    private suspend fun currentDocument(): Result<AppSettingsDocument> {
        if (isLocalOnly()) return Result.success(readCache() ?: AppSettingsDocument())

        return when (val result = apiClient.get<AppSettingsDocument>(APP_SETTINGS_PATH)) {
            is EmrgiResult.Success -> {
                writeCache(result.data)
                Result.success(result.data)
            }
            is EmrgiResult.Failure -> readCache()?.let { Result.success(it) }
                ?: Result.failure(Exception("Failed to load app settings: ${result.error}"))
        }
    }

    /**
     * Applies [edit] to the last-seen document (the cache, not a fresh GET — see class doc) and
     * PUTs it with that document's `updated_at`. On a 409 the current server document is
     * re-fetched, [edit] is re-applied on top of it, and the PUT is retried exactly once with
     * the fresh `updated_at`.
     */
    private suspend fun updateDocument(
        edit: (AppSettingsDocument) -> AppSettingsDocument
    ): Result<AppSettingsDocument> {
        val base = readCache() ?: AppSettingsDocument()
        if (isLocalOnly()) {
            val updated = edit(base)
            writeCache(updated)
            return Result.success(updated)
        }

        return putDocument(edit(base), edit)
    }

    private suspend fun putDocument(
        document: AppSettingsDocument,
        edit: (AppSettingsDocument) -> AppSettingsDocument,
        retried: Boolean = false
    ): Result<AppSettingsDocument> =
        when (val result = apiClient.put<AppSettingsDocument>(APP_SETTINGS_PATH, document)) {
            is EmrgiResult.Success -> {
                writeCache(result.data)
                Result.success(result.data)
            }
            is EmrgiResult.Failure -> if (!retried && result.error is EmrgiApiError.Conflict) {
                retryAfterConflict(edit)
            } else {
                Result.failure(Exception("Failed to save app settings: ${result.error}"))
            }
        }

    private suspend fun retryAfterConflict(
        edit: (AppSettingsDocument) -> AppSettingsDocument
    ): Result<AppSettingsDocument> =
        when (val server = apiClient.get<AppSettingsDocument>(APP_SETTINGS_PATH)) {
            is EmrgiResult.Success -> putDocument(edit(server.data), edit, retried = true)
            is EmrgiResult.Failure -> Result.failure(
                Exception("Failed to refetch app settings after 409: ${server.error}")
            )
        }

    private fun readCache(): AppSettingsDocument? =
        syncState.getSyncState(CACHE_KEY).executeAsOneOrNull()?.value_?.let {
            runCatching { json.decodeFromString<AppSettingsDocument>(it) }.getOrNull()
        }

    private fun writeCache(document: AppSettingsDocument) {
        syncState.setSyncState(key = CACHE_KEY, value = json.encodeToString(document))
    }
}
