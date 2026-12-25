package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.emrgi.dto.AppPreferencesDto
import eco.emergi.embit.data.emrgi.dto.AppSettingsDocument
import eco.emergi.embit.data.local.EmbitDatabase
import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EnergyProduct
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.UserPreferences
import eco.emergi.embit.domain.repositories.IAnalyticsConsentRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.IParticipationSettingsRepository
import eco.emergi.embit.domain.repositories.ISyncSettingsRepository
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val APP_SETTINGS_PATH = "/api/v1/me/app-settings"
private const val CACHE_KEY = "app_settings_cache"
private const val DIRTY_KEY = "app_settings_dirty"

/**
 * Backs [IUserPreferencesRepository], [ISyncSettingsRepository], [IParticipationSettingsRepository]
 * and [IAnalyticsConsentRepository] — the four settings-only slices of one backend document — with
 * `GET/PUT /api/v1/me/app-settings` (EMBIT-B6). All four Koin bindings point at the same instance
 * (see `PlatformModule.android.kt`).
 *
 * The whole document (`{sync, preferences, vpp, analytics_consent, updated_at}`) is fetched and
 * written as one unit: the backend keys it by member and stamps it with `updated_at` for
 * optimistic concurrency. A stale PUT (another write landed first) comes back as 409; the retry
 * re-fetches the current server document and re-applies only the section this call edited on
 * top of it — the server wins for every section this call did not touch — then PUTs once more
 * with the fresh stamp.
 *
 * Reads are offline-first: the last document (from a successful GET or PUT) is mirrored into
 * [EmbitDatabase]'s `SyncState` table under [CACHE_KEY], so a read always returns that cached
 * value immediately and — unless a write is still pending — kicks off a [backgroundScope] refresh
 * that updates the cache (and [documentFlow]) for the *next* read rather than blocking this one.
 * A PUT that fails with [EmrgiApiError.Network] (offline) is **not** treated as a failure: the
 * edited document is cached locally and flagged dirty under [DIRTY_KEY], and [retryPendingWrites]
 * — meant to be called by the app's regular sync run — flushes it with a single PUT once the
 * network recovers. When no bearer token is stored ("local-only mode" — no emrgi session) every
 * method serves and stores that cache alone and never calls the API.
 */
class EmrgiAppSettingsRepository(
    private val apiClient: EmrgiApiClient,
    private val tokenStore: TokenStore,
    private val database: EmbitDatabase,
    private val authRepository: IAuthRepository,
    private val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : IUserPreferencesRepository, ISyncSettingsRepository, IParticipationSettingsRepository, IAnalyticsConsentRepository {

    private val json = Json { ignoreUnknownKeys = true }
    private val syncState = database.syncStateQueries
    private val cacheMutex = Mutex()
    private val documentFlow = MutableStateFlow(readCacheUnlocked())

    override suspend fun getUserPreferences(): Result<UserPreferences> =
        currentDocument().map { it.toUserPreferences() }

    override fun observeUserPreferences(): Flow<UserPreferences> =
        documentFlow.map { (it ?: AppSettingsDocument()).toUserPreferences() }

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

    override suspend fun getSyncSettings(): Result<SyncSettings> = currentDocument().map { it.sync }

    override suspend fun saveSyncSettings(settings: SyncSettings): Result<Unit> =
        updateDocument { it.copy(sync = settings) }.map { }

    override suspend fun getParticipationSettings(): Result<ParticipationSettings> =
        currentDocument().map { it.vpp }

    override suspend fun saveParticipationSettings(settings: ParticipationSettings): Result<Unit> =
        updateDocument { it.copy(vpp = settings) }.map { }

    override suspend fun getAnalyticsConsent(): Result<AnalyticsConsent> =
        currentDocument().map { it.analyticsConsent }

    override suspend fun saveAnalyticsConsent(consent: AnalyticsConsent): Result<Unit> =
        updateDocument { it.copy(analyticsConsent = consent) }.map { }

    /**
     * Flushes a dirty write queued by a previous offline [updateDocument] call. Meant to be
     * invoked by the app's regular sync run (e.g. a periodic worker); a no-op when there is
     * nothing pending or the repository is in local-only mode.
     */
    suspend fun retryPendingWrites(): Result<Unit> {
        if (isLocalOnly() || !isDirty()) return Result.success(Unit)
        val pending = readCache() ?: return Result.success(Unit).also { clearDirty() }
        return putDocument(pending, edit = { pending }).map { }
    }

    private suspend fun AppSettingsDocument.toUserPreferences(): UserPreferences =
        preferences.toUserPreferences(
            userId = currentUserId(),
            vppParticipationEnabled = vpp.enabled,
            updatedAt = updatedAt
        )

    private suspend fun currentUserId(): String = authRepository.getCurrentUser()?.uid ?: ""

    /** True when there is no stored bearer token — "local-only mode": settings stay on-device only. */
    private suspend fun isLocalOnly(): Boolean = tokenStore.getToken() == null

    /**
     * Local-only mode serves the cache directly. Otherwise a cached document is served
     * immediately and refreshed in [backgroundScope] (skipped while a write is still pending, so
     * a background refresh can never clobber an unsynced local edit); with no cache yet, the
     * first read blocks on a synchronous GET.
     */
    private suspend fun currentDocument(): Result<AppSettingsDocument> {
        if (isLocalOnly()) return Result.success(readCache() ?: AppSettingsDocument())

        val cached = readCache() ?: return fetchFreshDocument()
        if (!isDirty()) refreshInBackground()
        return Result.success(cached)
    }

    private fun refreshInBackground() {
        backgroundScope.launch { fetchFreshDocument() }
    }

    private suspend fun fetchFreshDocument(): Result<AppSettingsDocument> =
        when (val result = apiClient.get<AppSettingsDocument>(APP_SETTINGS_PATH)) {
            is EmrgiResult.Success -> {
                writeCache(result.data)
                clearDirty()
                Result.success(result.data)
            }
            is EmrgiResult.Failure -> Result.failure(Exception("Failed to load app settings: ${result.error}"))
        }

    /**
     * Applies [edit] to the last-seen document (the cache, never `updated_at = 0` defaults — a
     * missing cache is backfilled with a real GET first) and PUTs it with that document's
     * `updated_at`. On a 409 the current server document is re-fetched, [edit] is re-applied on
     * top of it, and the PUT is retried exactly once with the fresh `updated_at`. On a network
     * failure (offline) the edited document is cached and flagged dirty instead of failing.
     */
    private suspend fun updateDocument(
        edit: (AppSettingsDocument) -> AppSettingsDocument
    ): Result<AppSettingsDocument> {
        if (isLocalOnly()) {
            val updated = edit(readCache() ?: AppSettingsDocument())
            writeCache(updated)
            return Result.success(updated)
        }

        val base = readCache() ?: fetchFreshDocument().getOrElse { return Result.failure(it) }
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
                clearDirty()
                Result.success(result.data)
            }
            is EmrgiResult.Failure -> when {
                result.error is EmrgiApiError.Network -> {
                    writeCache(document)
                    markDirty()
                    Result.success(document)
                }
                !retried && result.error is EmrgiApiError.Conflict -> retryAfterConflict(edit)
                else -> Result.failure(Exception("Failed to save app settings: ${result.error}"))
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

    /**
     * [backgroundScope] runs refreshes concurrently with whatever coroutine is reading or
     * writing the cache in the foreground, so every access to [syncState] and [documentFlow] is
     * serialized through [cacheMutex] (the only exception is [readCacheUnlocked] at construction
     * time, before this instance is reachable from any other coroutine).
     */
    private fun readCacheUnlocked(): AppSettingsDocument? =
        syncState.getSyncState(CACHE_KEY).executeAsOneOrNull()?.value_?.let {
            runCatching { json.decodeFromString<AppSettingsDocument>(it) }.getOrNull()
        }

    private suspend fun readCache(): AppSettingsDocument? = cacheMutex.withLock { readCacheUnlocked() }

    private suspend fun writeCache(document: AppSettingsDocument) = cacheMutex.withLock {
        syncState.setSyncState(key = CACHE_KEY, value = json.encodeToString(document))
        documentFlow.value = document
    }

    private suspend fun isDirty(): Boolean = cacheMutex.withLock {
        syncState.getSyncState(DIRTY_KEY).executeAsOneOrNull()?.value_ == "true"
    }

    private suspend fun markDirty() = cacheMutex.withLock { syncState.setSyncState(key = DIRTY_KEY, value = "true") }

    private suspend fun clearDirty() = cacheMutex.withLock { syncState.setSyncState(key = DIRTY_KEY, value = "false") }
}
