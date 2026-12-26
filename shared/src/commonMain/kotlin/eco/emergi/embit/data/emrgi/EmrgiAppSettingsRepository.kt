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
    private val flushMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private var loaded = false
    private var serverDocCache: AppSettingsWire? = null
    private var dirtyCache = DirtyEdits()
    private var generation = 0
    private val visibleFlow = MutableStateFlow(AppSettingsWire())

    /**
     * The bucket [serverDocCache] and [dirtyCache] are persisted under: [LOCAL_MEMBER_KEY]
     * before any sign-in, else a stable (non-reversible) hash of the current bearer so two
     * members signed into the same device never see each other's cache (see
     * [loadIfNeededLocked]).
     */
    private var activeMemberKey: String = LOCAL_MEMBER_KEY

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
        applyPreferencesPatch(PreferencesPatch(location = location))

    override suspend fun updateEnergyProduct(energyProduct: EnergyProduct): Result<Unit> =
        applyPreferencesPatch(PreferencesPatch(energyProductType = energyProduct.type))

    override suspend fun updateNotificationsEnabled(enabled: Boolean): Result<Unit> =
        applyPreferencesPatch(PreferencesPatch(notificationsEnabled = enabled))

    override suspend fun updateOptimalChargingEnabled(enabled: Boolean): Result<Unit> =
        applyPreferencesPatch(PreferencesPatch(optimalChargingEnabled = enabled))

    override suspend fun updateTheme(theme: String): Result<Unit> =
        applyPreferencesPatch(PreferencesPatch(theme = theme))

    override suspend fun updateHighContrastMode(enabled: Boolean): Result<Unit> =
        applyPreferencesPatch(PreferencesPatch(highContrastMode = enabled))

    /**
     * Records [patch] as an explicit field SET - unlike [applyLocalEdit], it never diffs against a
     * baseline snapshot, so setting a field to a value that happens to equal its default (or the
     * server's current value) is still recorded as dirty rather than silently dropped. Building
     * the patch directly (instead of reading the current document and diffing the result) also
     * means a single-field update can never mark any other field as locally edited, even if a
     * background refresh is racing concurrently.
     */
    private suspend fun applyPreferencesPatch(patch: PreferencesPatch): Result<Unit> {
        mutex.withLock {
            loadIfNeededLocked()
            dirtyCache = dirtyCache.copy(
                keys = dirtyCache.keys + SettingsKey.PREFERENCES,
                preferences = mergePatch(dirtyCache.preferences, patch)
            )
            generation += 1
            persistDirty(dirtyCache)
            visibleFlow.value = mergeServerWithDirty(serverDocCache ?: AppSettingsWire(), dirtyCache)
        }
        return attemptFlush()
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

    /**
     * Loads the cache once per new collector and follows the live [visibleFlow] from there - so a
     * cold [observeUserPreferences]/[getAnalyticsConsent] subscriber's first emission is always
     * the cached document (or defaults, plus any already-dirty local edit, if the cache is empty)
     * rather than blocking on the network: [ensureLoaded] never makes a request, and the baseline
     * fetch this triggers via [maybeRefreshInBackground] always runs in [scope], never on the
     * collector itself - unlike [currentView], which a caller needing a real baseline (not just an
     * immediate, possibly-stale emission) can still await.
     */
    private fun observeView(): Flow<AppSettingsWire> = flow {
        ensureLoaded()
        maybeRefreshInBackground()
        emitAll(visibleFlow)
    }

    /**
     * Always re-acquires [mutex] (rather than short-circuiting once [loaded] is true) so every
     * read notices a member switch via [loadIfNeededLocked] - the check itself is cheap once
     * loaded, since it only compares the active cache bucket to the current bearer.
     */
    private suspend fun ensureLoaded() {
        mutex.withLock {
            loadIfNeededLocked()
            visibleFlow.value = mergeServerWithDirty(serverDocCache ?: AppSettingsWire(), dirtyCache)
        }
    }

    /**
     * Must be called while holding [mutex]. Loads the cache for the bucket the current bearer
     * maps to, detecting a member switch since the last call:
     *  - local-only edits (bucket [LOCAL_MEMBER_KEY]) adopted by a sign-in keep their in-memory
     *    [dirtyCache] - they are not yet confirmed for any member, so they become this member's
     *    pending edits instead of being reloaded (and thus dropped) from an empty member bucket.
     *  - leaving a real member's bucket - signing out (bucket becomes [LOCAL_MEMBER_KEY] again)
     *    or a different member signing in without this repository observing the sign-out in
     *    between - clears that member's persisted cache and resets the in-memory state, so
     *    their settings can never leak into whoever/whatever comes next. [generation] is bumped
     *    so an in-flight fetch or flush started under their session is discarded if it lands
     *    after the switch (the same guard [applyFetchedDoc]/[finishFlush] use for a stale GET).
     */
    private suspend fun loadIfNeededLocked() {
        val currentKey = memberKey(tokenStore.getToken())
        if (loaded) {
            if (currentKey == activeMemberKey) return
            if (activeMemberKey != LOCAL_MEMBER_KEY) {
                syncStateStore.clear(serverDocKey(activeMemberKey))
                syncStateStore.clear(dirtyKey(activeMemberKey))
                serverDocCache = null
                dirtyCache = DirtyEdits()
                generation += 1
                visibleFlow.value = AppSettingsWire()
            } else {
                syncStateStore.clear(dirtyKey(LOCAL_MEMBER_KEY))
                activeMemberKey = currentKey
                persistDirty(dirtyCache)
                return
            }
        }
        activeMemberKey = currentKey
        serverDocCache = loadServerDocFromCache()
        dirtyCache = loadDirtyFromCache()
        if (currentKey != LOCAL_MEMBER_KEY) adoptLeftoverLocalDirtyEdits()
        loaded = true
    }

    /** A stable, non-reversible per-session cache bucket: never the bearer itself, so a plain
     * (unencrypted) [SyncStateStore] row never holds a usable credential. */
    private fun memberKey(token: String?): String = token?.let(::fnv1a64Hex) ?: LOCAL_MEMBER_KEY

    /**
     * Must be called while holding [mutex], with [activeMemberKey] already set to a real
     * member's bucket. Folds in any local-only edit still sitting in the [LOCAL_MEMBER_KEY]
     * bucket - covers a cold restart where the process died before an earlier sign-in's
     * in-memory migration (the local-to-member branch of [loadIfNeededLocked]) ever ran, so
     * that edit would otherwise never reach any member bucket.
     */
    private suspend fun adoptLeftoverLocalDirtyEdits() {
        val local = syncStateStore.get(dirtyKey(LOCAL_MEMBER_KEY))
            ?.let { runCatching { json.decodeFromString(DirtyEdits.serializer(), it) }.getOrNull() }
            ?: return
        if (local.keys.isEmpty()) return
        dirtyCache = mergeDirty(dirtyCache, local)
        syncStateStore.clear(dirtyKey(LOCAL_MEMBER_KEY))
        persistDirty(dirtyCache)
    }

    /** No cached server doc yet: fetch (and wait) so a real baseline exists. Otherwise, refresh
     * the cache for next time without making this read wait on the network. Local-only mode
     * (no token) never makes a request either way. */
    private suspend fun maybeRefresh() {
        if (tokenStore.getToken() == null) return
        if (serverDocCache == null) fetchAndStore() else scheduleBackgroundRefresh()
    }

    /** Like [maybeRefresh], but never blocks on the network even when the cache is empty - used by
     * [observeView] so a cold Flow collector's first emission never waits on a baseline fetch. */
    private suspend fun maybeRefreshInBackground() {
        if (tokenStore.getToken() == null) return
        scheduleBackgroundRefresh()
    }

    /**
     * There is no cached baseline yet, so (unlike [scheduleBackgroundRefresh]) there is nothing to
     * fall back on: discarding this fetch just because a local edit raced ahead of it and bumped
     * [generation] would leave [serverDocCache] empty forever. [applyInitialFetchedDoc] keeps it
     * regardless of [generation] - any edit recorded in the meantime is still merged on top via
     * the latest [dirtyCache] - and only discards it if the member switched or something else
     * (a flush, a concurrent fetch) already populated [serverDocCache] while this one was in
     * flight.
     */
    private suspend fun fetchAndStore() {
        val memberAtStart = mutex.withLock { activeMemberKey }
        fetchFromServer().onSuccess { doc -> applyInitialFetchedDoc(doc, memberAtStart) }
    }

    private suspend fun scheduleBackgroundRefresh() {
        val gen = mutex.withLock { generation }
        scope.launch {
            fetchFromServer().onSuccess { doc -> applyFetchedDoc(doc, gen) }
        }
    }

    private suspend fun applyInitialFetchedDoc(doc: AppSettingsWire, memberAtStart: String) {
        mutex.withLock {
            if (activeMemberKey != memberAtStart || serverDocCache != null) return@withLock
            serverDocCache = doc
            persistServerDoc(doc)
            visibleFlow.value = mergeServerWithDirty(doc, dirtyCache)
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

    /**
     * Serialized by [flushMutex] so two overlapping callers (e.g. a sync run's [retryPendingWrites]
     * racing an edit's own flush) never both PUT the same baseline `updated_at`: the second caller
     * waits for the first to finish, then re-reads [dirtyCache] - finding nothing left to flush if
     * the first call already committed it.
     */
    private suspend fun attemptFlush(): Result<Unit> {
        if (tokenStore.getToken() == null) return Result.success(Unit)
        ensureLoaded()
        return flushMutex.withLock { doFlush() }
    }

    private suspend fun doFlush(): Result<Unit> {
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

    /**
     * Only clears the dirty cache when no newer local edit raced ahead of this flush (see
     * [applyFetchedDoc]); otherwise the newer edit stays dirty for the next flush attempt.
     * Bumps [generation] on a successful commit so a GET that started before this PUT - and so
     * captured a now-stale generation - is discarded by [applyFetchedDoc] if it lands late,
     * instead of overwriting the document this flush just committed.
     */
    private suspend fun finishFlush(serverResult: AppSettingsWire, attemptGen: Int): Result<Unit> {
        mutex.withLock {
            if (generation != attemptGen) return@withLock
            serverDocCache = serverResult
            dirtyCache = DirtyEdits()
            generation += 1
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
        syncStateStore.set(serverDocKey(activeMemberKey), json.encodeToString(AppSettingsWire.serializer(), doc))
    }

    private suspend fun loadServerDocFromCache(): AppSettingsWire? =
        syncStateStore.get(serverDocKey(activeMemberKey))
            ?.let { runCatching { json.decodeFromString(AppSettingsWire.serializer(), it) }.getOrNull() }

    private suspend fun persistDirty(dirty: DirtyEdits) {
        if (dirty.keys.isEmpty()) syncStateStore.clear(dirtyKey(activeMemberKey))
        else syncStateStore.set(dirtyKey(activeMemberKey), json.encodeToString(DirtyEdits.serializer(), dirty))
    }

    private suspend fun loadDirtyFromCache(): DirtyEdits =
        syncStateStore.get(dirtyKey(activeMemberKey))
            ?.let { runCatching { json.decodeFromString(DirtyEdits.serializer(), it) }.getOrNull() }
            ?: DirtyEdits()

    private fun serverDocKey(memberKey: String) = "$KEY_SERVER_DOC:$memberKey"

    private fun dirtyKey(memberKey: String) = "$KEY_DIRTY:$memberKey"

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
        const val LOCAL_MEMBER_KEY = "local-only"
    }
}

/**
 * 64-bit FNV-1a, hex-encoded. Not cryptographic - only used to bucket an on-device cache per
 * bearer without ever persisting the bearer itself in plain (unencrypted) [SyncStateStore].
 */
private fun fnv1a64Hex(value: String): String {
    var hash = -3750763034362895579L // FNV offset basis
    for (byte in value.encodeToByteArray()) {
        hash = hash xor byte.toLong()
        hash *= 1099511628211L // FNV prime
    }
    return hash.toULong().toString(16)
}
