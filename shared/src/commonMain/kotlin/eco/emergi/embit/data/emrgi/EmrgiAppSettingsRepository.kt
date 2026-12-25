package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.SyncStateStore
import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EnergyProduct
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.UserPreferences
import eco.emergi.embit.domain.repositories.IAnalyticsConsentRepository
import eco.emergi.embit.domain.repositories.IParticipationSettingsRepository
import eco.emergi.embit.domain.repositories.ISyncSettingsRepository
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * Backs [IUserPreferencesRepository], [ISyncSettingsRepository], [IParticipationSettingsRepository]
 * and [IAnalyticsConsentRepository] with the single `GET`/`PUT /api/v1/me/app-settings` document
 * (card EMBIT-A5): `{sync, preferences, vpp, analytics_consent, updated_at}`.
 *
 * Offline-first: every read is served from the [syncStateStore] cache first ([currentView]); a
 * write ([applyLocalEdit]) updates that cache (and [visibleFlow]) immediately and only then tries
 * to reach the server. A write that cannot reach the server (offline, or made before ever signing
 * in - "local-only mode") stays recorded in [DirtyEdits] rather than being discarded, and is
 * retried by [retryPendingWrites] - called at the start of every sync run - or by the next read
 * once a token is present. [generation] guards every cache mutation so a slow background refresh
 * that resolves after a newer local edit can never clobber that edit (see [applyFetchedDoc] and
 * [finishFlush]).
 *
 * A write is flushed with `PUT`'s own optimistic concurrency: a 409 means another device changed
 * the document first, so [retryFlushAfterConflict] re-fetches it and re-applies only the locally
 * dirty keys before retrying once more - the server's value wins for every other key.
 */
class EmrgiAppSettingsRepository(
    private val apiClient: EmrgiApiClient,
    private val syncStateStore: SyncStateStore,
    private val tokenStore: TokenStore,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) : IUserPreferencesRepository, ISyncSettingsRepository, IParticipationSettingsRepository, IAnalyticsConsentRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private var loaded = false
    private var serverDocCache: AppSettingsWire? = null
    private var dirtyCache = DirtyEdits()
    private var generation = 0
    private val visibleFlow = MutableStateFlow(AppSettingsWire())

    // --- IUserPreferencesRepository -----------------------------------------------------------

    override suspend fun getUserPreferences(): Result<UserPreferences> {
        val view = currentView()
        return Result.success(view.preferences.toDomain(userId = "", updatedAt = view.updatedAt))
    }

    override fun observeUserPreferences(): Flow<UserPreferences> =
        observeView().map { it.preferences.toDomain(userId = "", updatedAt = it.updatedAt) }

    override suspend fun saveUserPreferences(preferences: UserPreferences): Result<Unit> {
        applyLocalEdit(SettingsKey.PREFERENCES) { it.copy(preferences = preferences.toWire()) }
        return Result.success(Unit)
    }

    override suspend fun updateLocation(location: String): Result<Unit> =
        updatePreferences { it.copy(location = location) }

    override suspend fun updateEnergyProduct(energyProduct: EnergyProduct): Result<Unit> =
        updatePreferences { it.copy(energyProductType = energyProduct.type) }

    override suspend fun updateNotificationsEnabled(enabled: Boolean): Result<Unit> =
        updatePreferences { it.copy(notificationsEnabled = enabled) }

    override suspend fun updateOptimalChargingEnabled(enabled: Boolean): Result<Unit> =
        updatePreferences { it.copy(optimalChargingEnabled = enabled) }

    override suspend fun updateTheme(theme: String): Result<Unit> =
        updatePreferences { it.copy(theme = theme) }

    override suspend fun updateHighContrastMode(enabled: Boolean): Result<Unit> =
        updatePreferences { it.copy(highContrastMode = enabled) }

    private suspend fun updatePreferences(mutate: (UserPreferences) -> UserPreferences): Result<Unit> {
        val current = getUserPreferences().getOrElse { UserPreferences(userId = "") }
        return saveUserPreferences(mutate(current))
    }

    // --- ISyncSettingsRepository ---------------------------------------------------------------

    override suspend fun getSyncSettings(): Result<SyncSettings> = Result.success(currentView().sync)

    override suspend fun saveSyncSettings(settings: SyncSettings): Result<Unit> {
        applyLocalEdit(SettingsKey.SYNC) { it.copy(sync = settings) }
        return Result.success(Unit)
    }

    // --- IParticipationSettingsRepository -------------------------------------------------------

    override suspend fun getParticipationSettings(): ParticipationSettings = currentView().vpp

    override suspend fun updateParticipationSettings(settings: ParticipationSettings) {
        applyLocalEdit(SettingsKey.VPP) { it.copy(vpp = settings) }
    }

    // --- IAnalyticsConsentRepository -------------------------------------------------------------

    override fun getAnalyticsConsent(): Flow<AnalyticsConsent> = observeView().map { it.analyticsConsent }

    override suspend fun updateAnalyticsConsent(consent: AnalyticsConsent): Result<Unit> {
        applyLocalEdit(SettingsKey.ANALYTICS_CONSENT) { it.copy(analyticsConsent = consent) }
        return Result.success(Unit)
    }

    // --- IAppSettingsRepository ------------------------------------------------------------------

    override suspend fun retryPendingWrites(): Result<Unit> = attemptFlush()

    // --- Reads: cache-first, with a blocking first fetch or a background refresh ----------------

    private suspend fun currentView(): AppSettingsWire {
        ensureLoaded()
        maybeRefresh()
        return mutex.withLock { mergeServerWithDirty(serverDocCache ?: AppSettingsWire(), dirtyCache) }
    }

    /** Loads the cache (and kicks off a refresh) once per new collector, then follows the live
     * [visibleFlow] - so a cold [observeUserPreferences]/[getAnalyticsConsent] subscriber sees the
     * cache/server value instead of being stuck on [AppSettingsWire]'s in-memory defaults. */
    private fun observeView(): Flow<AppSettingsWire> = flow {
        currentView()
        emitAll(visibleFlow)
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            loadIfNeededLocked()
            visibleFlow.value = mergeServerWithDirty(serverDocCache ?: AppSettingsWire(), dirtyCache)
        }
    }

    /** Must be called while holding [mutex]. */
    private suspend fun loadIfNeededLocked() {
        if (loaded) return
        serverDocCache = loadServerDocFromCache()
        dirtyCache = loadDirtyFromCache()
        loaded = true
    }

    /** No cached server doc yet: fetch (and wait) so a real baseline exists. Otherwise, refresh
     * the cache for next time without making this read wait on the network. Local-only mode
     * (no token) never makes a request either way. */
    private suspend fun maybeRefresh() {
        if (tokenStore.getToken() == null) return
        if (serverDocCache == null) fetchAndStore() else scheduleBackgroundRefresh()
    }

    private suspend fun fetchAndStore() {
        val gen = mutex.withLock { generation }
        fetchFromServer().onSuccess { doc -> applyFetchedDoc(doc, gen) }
    }

    private suspend fun scheduleBackgroundRefresh() {
        val gen = mutex.withLock { generation }
        scope.launch {
            fetchFromServer().onSuccess { doc -> applyFetchedDoc(doc, gen) }
        }
    }

    /** Only applied when no local write happened since [gen] was captured: a slow refresh that
     * resolves after a newer edit must never clobber that edit's dirty cache. */
    private suspend fun applyFetchedDoc(doc: AppSettingsWire, gen: Int) {
        mutex.withLock {
            if (generation != gen) return@withLock
            serverDocCache = doc
            persistServerDoc(doc)
            visibleFlow.value = mergeServerWithDirty(doc, dirtyCache)
        }
    }

    // --- Writes: cache immediately, then best-effort flush ---------------------------------------

    private suspend fun applyLocalEdit(key: SettingsKey, mutate: (AppSettingsWire) -> AppSettingsWire) {
        mutex.withLock {
            loadIfNeededLocked()
            val base = mergeServerWithDirty(serverDocCache ?: AppSettingsWire(), dirtyCache)
            val mutated = mutate(base)
            dirtyCache = dirtyCache.with(key, base, mutated)
            generation += 1
            persistDirty(dirtyCache)
            visibleFlow.value = mergeServerWithDirty(serverDocCache ?: AppSettingsWire(), dirtyCache)
        }
        attemptFlush()
    }

    // --- Flush: PUT the merged document, merging on a 409 and retrying once ----------------------

    private suspend fun attemptFlush(): Result<Unit> {
        if (tokenStore.getToken() == null) return Result.success(Unit)
        ensureLoaded()
        val (dirty, attemptGen, cachedServer) = mutex.withLock { Triple(dirtyCache, generation, serverDocCache) }
        if (dirty.keys.isEmpty()) return Result.success(Unit)

        val baseline = cachedServer ?: fetchFromServer().getOrNull() ?: return Result.success(Unit)
        val merged = mergeServerWithDirty(baseline, dirty)
        return when (val result = putToServer(merged.copy(updatedAt = baseline.updatedAt))) {
            is EmrgiResult.Success -> finishFlush(result.data, attemptGen)
            is EmrgiResult.Failure ->
                if (result.error is EmrgiApiError.Conflict) retryFlushAfterConflict(dirty, attemptGen)
                else Result.success(Unit)
        }
    }

    private suspend fun retryFlushAfterConflict(dirty: DirtyEdits, attemptGen: Int): Result<Unit> {
        val refetched = fetchFromServer().getOrNull() ?: return Result.success(Unit)
        val merged = mergeServerWithDirty(refetched, dirty)
        return when (val result = putToServer(merged.copy(updatedAt = refetched.updatedAt))) {
            is EmrgiResult.Success -> finishFlush(result.data, attemptGen)
            is EmrgiResult.Failure -> Result.success(Unit)
        }
    }

    /** Only clears the dirty cache when no newer local edit raced ahead of this flush (see
     * [applyFetchedDoc]); otherwise the newer edit stays dirty for the next flush attempt. */
    private suspend fun finishFlush(serverResult: AppSettingsWire, attemptGen: Int): Result<Unit> {
        mutex.withLock {
            if (generation != attemptGen) return@withLock
            serverDocCache = serverResult
            dirtyCache = DirtyEdits()
            persistServerDoc(serverResult)
            persistDirty(dirtyCache)
            visibleFlow.value = serverResult
        }
        return Result.success(Unit)
    }

    // --- Network + cache plumbing ------------------------------------------------------------------

    private suspend fun fetchFromServer(): Result<AppSettingsWire> =
        when (val result = apiClient.get<AppSettingsWire>(APP_SETTINGS_PATH)) {
            is EmrgiResult.Success -> Result.success(result.data)
            is EmrgiResult.Failure -> Result.failure(Exception(describe(result.error)))
        }

    private suspend fun putToServer(doc: AppSettingsWire): EmrgiResult<AppSettingsWire> =
        apiClient.put<AppSettingsWire, AppSettingsWire>(APP_SETTINGS_PATH, doc)

    private suspend fun persistServerDoc(doc: AppSettingsWire) {
        syncStateStore.set(KEY_SERVER_DOC, json.encodeToString(AppSettingsWire.serializer(), doc))
    }

    private suspend fun loadServerDocFromCache(): AppSettingsWire? =
        syncStateStore.get(KEY_SERVER_DOC)
            ?.let { runCatching { json.decodeFromString(AppSettingsWire.serializer(), it) }.getOrNull() }

    private suspend fun persistDirty(dirty: DirtyEdits) {
        if (dirty.keys.isEmpty()) syncStateStore.clear(KEY_DIRTY)
        else syncStateStore.set(KEY_DIRTY, json.encodeToString(DirtyEdits.serializer(), dirty))
    }

    private suspend fun loadDirtyFromCache(): DirtyEdits =
        syncStateStore.get(KEY_DIRTY)
            ?.let { runCatching { json.decodeFromString(DirtyEdits.serializer(), it) }.getOrNull() }
            ?: DirtyEdits()

    private fun describe(error: EmrgiApiError): String = when (error) {
        EmrgiApiError.Unauthorized -> "Not authenticated"
        is EmrgiApiError.RateLimited -> "Rate limited"
        EmrgiApiError.FeatureOff -> "app-settings is off"
        EmrgiApiError.NotFound -> "Not found"
        EmrgiApiError.PayloadTooLarge -> "Payload too large"
        is EmrgiApiError.Conflict -> "Conflict: ${error.body}"
        is EmrgiApiError.Forbidden -> "Forbidden: ${error.body}"
        is EmrgiApiError.Server -> "Server error ${error.statusCode}"
        is EmrgiApiError.Network -> "Network error: ${error.cause.message}"
    }

    private companion object {
        const val APP_SETTINGS_PATH = "/api/v1/me/app-settings"
        const val KEY_SERVER_DOC = "app_settings_server_doc"
        const val KEY_DIRTY = "app_settings_dirty"
    }
}
