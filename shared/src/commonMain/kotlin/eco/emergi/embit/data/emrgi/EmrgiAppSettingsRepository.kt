package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.SyncStateStore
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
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
 *
 * [memberKey] buckets the cache by the signed-in account's stable Firebase uid ([authRepository]),
 * never by the bearer itself - a bearer refresh (the same account, a new token string) must never
 * look like a member switch and clear a pending edit or the cached document (card EMBIT-A5, round
 * 9). [tokenStore]'s own `tokenFlow` is also collected in [scope] so a sign-out, a 401, or a
 * (possibly conflated) switch straight to a different member's token clears the signed-out
 * member's cache immediately, even if nothing calls a getter afterwards (see
 * [clearActiveMemberCacheOnSignOut] and [reactToPossibleMemberSwitch]). A flush in progress does
 * not rely on that collector alone, though: [stillCurrent] re-derives [memberKey] fresh from the
 * live [tokenStore]/[authRepository] before every `PUT`, so a flush can never be committed under a
 * different member's bearer than the one it started under even if the collector's own bookkeeping
 * hasn't caught up yet (card EMBIT-A20).
 */
class EmrgiAppSettingsRepository(
    private val apiClient: EmrgiApiClient,
    private val syncStateStore: SyncStateStore,
    private val tokenStore: TokenStore,
    private val authRepository: IAuthRepository,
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
     * before any sign-in, else a stable (non-reversible) hash of the signed-in account's Firebase
     * uid, so two members signed into the same device never see each other's cache (see
     * [loadIfNeededLocked]).
     */
    private var activeMemberKey: String = LOCAL_MEMBER_KEY

    /**
     * The last token value this repository has observed from [tokenStore], read synchronously
     * (via [kotlinx.coroutines.flow.StateFlow.value], not the suspending collector below) at
     * construction time so it reflects whatever token was current the instant this repository
     * was built - before [handleTokenFlowUpdate] ever gets a chance to run. See
     * [handleTokenFlowUpdate] for why that matters (card EMBIT-A20).
     */
    private var lastKnownToken: String? = tokenStore.tokenFlow.value

    init {
        // Reacts to tokenStore.tokenFlow as soon as it changes, rather than waiting for the next
        // getter call to notice via loadIfNeededLocked.
        scope.launch {
            tokenStore.tokenFlow.collect { token -> handleTokenFlowUpdate(token) }
        }
    }

    /**
     * A [kotlinx.coroutines.flow.StateFlow] conflates emissions nobody is actively collecting:
     * if this repository's own collector coroutine above hasn't been scheduled yet (e.g. a test
     * dispatcher that never yielded, or just unlucky scheduling), a sign-out immediately followed
     * by a different member's sign-in can be collapsed into a single non-null -> non-null jump,
     * with the intermediate null never observed here at all. Relying solely on "token went null"
     * (as before) would then never notice the switch happened, which is exactly the hole
     * [doFlush]/[stillCurrent] independently guard against for an in-flight flush - but an
     * already-subscribed [observeUserPreferences]/[getAnalyticsConsent] collector still deserves
     * to reset promptly rather than wait for the next getter call, so any non-null token that
     * differs from the previously observed one is treated the same as an explicit sign-out +
     * sign-in via [reactToPossibleMemberSwitch]. A same-account bearer refresh (card EMBIT-A5,
     * round 9 item 1) still changes the token string on every emission, but is still a no-op
     * there: it re-derives the real account from [memberKey], never from the token string itself.
     */
    private suspend fun handleTokenFlowUpdate(token: String?) {
        val previous = lastKnownToken
        lastKnownToken = token
        if (token == null) {
            clearActiveMemberCacheOnSignOut()
        } else if (previous != null && previous != token) {
            reactToPossibleMemberSwitch()
        }
    }

    /**
     * Re-derives [memberKey] from the now-current bearer and clears the previously active
     * member's cache if it turns out to point at a different bucket than [activeMemberKey] - the
     * same comparison [loadIfNeededLocked] performs on every read, run here proactively so an
     * already-subscribed collector resets without needing a further getter call. Unlike an
     * earlier version of this method, this never short-circuits on `!loaded`: a switch that lands
     * while a baseline fetch is still in flight (so this repository hasn't finished its first load
     * for the bucket it is about to leave) must still bump [generation] and move
     * [activeMemberKey] off that bucket - otherwise [applyInitialFetchedDoc]/[applyFetchedDoc]
     * would see their own stale `memberAtStart`/`generation` snapshot still matches once that
     * fetch lands, and apply the departed member's document on top of whoever is active now
     * (card EMBIT-A20, round 2 item 2).
     */
    private suspend fun reactToPossibleMemberSwitch() {
        mutex.withLock {
            val currentKey = memberKey()
            if (currentKey == activeMemberKey) return@withLock
            if (activeMemberKey != LOCAL_MEMBER_KEY) clearActiveMemberCacheLocked()
            activeMemberKey = currentKey
            loaded = false
        }
    }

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

    override fun observeSyncSettings(): Flow<SyncSettings> = observeView().map { it.sync }

    override suspend fun saveSyncSettings(settings: SyncSettings): Result<Unit> {
        applyLocalEdit(SettingsKey.SYNC) { it.copy(sync = settings) }
        return Result.success(Unit)
    }

    // --- IParticipationSettingsRepository -------------------------------------------------------

    override suspend fun getParticipationSettings(): ParticipationSettings = currentView().vpp

    override fun observeParticipationSettings(): Flow<ParticipationSettings> = observeView().map { it.vpp }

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

    // --- Reads: always cache-first, the fetch itself never blocks the caller ---------------------

    /**
     * Returns the cached (or, on an empty cache, default-plus-dirty-edits) view immediately and
     * kicks off a fetch in [scope] rather than awaiting it - so a one-shot getter (e.g.
     * [getUserPreferences]) never blocks the caller on the network, exactly like [observeView]
     * (card EMBIT-A5, round 9). Callers that need the real baseline to be in before they proceed
     * (e.g. [doFlush]) fetch it explicitly themselves instead of relying on this to block.
     */
    private suspend fun currentView(): AppSettingsWire {
        ensureLoaded()
        refreshInBackground()
        return mutex.withLock { mergeServerWithDirty(serverDocCache ?: AppSettingsWire(), dirtyCache) }
    }

    /**
     * Loads the cache once per new collector and follows the live [visibleFlow] from there - so a
     * cold [observeUserPreferences]/[getAnalyticsConsent] subscriber's first emission is always
     * the cached document (or defaults, plus any already-dirty local edit, if the cache is empty)
     * rather than blocking on the network: [ensureLoaded] never makes a request, and the baseline
     * fetch this triggers via [refreshInBackground] always runs in [scope], never on the
     * collector itself.
     */
    private fun observeView(): Flow<AppSettingsWire> = flow {
        ensureLoaded()
        refreshInBackground()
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
        val currentKey = memberKey()
        if (loaded) {
            if (currentKey == activeMemberKey) return
            if (activeMemberKey != LOCAL_MEMBER_KEY) {
                clearActiveMemberCacheLocked()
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

    /**
     * A stable, non-reversible per-session cache bucket, keyed on the signed-in account's own
     * identity - [IAuthRepository.getCurrentUser]'s Firebase uid - rather than the emrgi bearer
     * itself: refreshing that bearer (the same account, a new token string) must stay in the same
     * bucket (card EMBIT-A5, round 9), and hashing rather than persisting the uid directly means a
     * plain (unencrypted) [SyncStateStore] row never holds a usable credential either. No token at
     * all (never signed in, or signed out) always means [LOCAL_MEMBER_KEY], regardless of what
     * [IAuthRepository] reports - without a bearer this device cannot talk to the backend, so it
     * must never be treated as if it were some specific member's session.
     */
    private suspend fun memberKey(): String {
        if (tokenStore.getToken() == null) return LOCAL_MEMBER_KEY
        return authRepository.getCurrentUser()?.uid?.let(::fnv1a64Hex) ?: LOCAL_MEMBER_KEY
    }

    /**
     * Must be called while holding [mutex], with [activeMemberKey] still pointing at the real
     * member's bucket being left (by an explicit switch in [loadIfNeededLocked], or a reactive
     * sign-out/401 in [clearActiveMemberCacheOnSignOut]). Clears that bucket's persisted cache and
     * resets the in-memory/live state so it can never leak into whoever/whatever comes next.
     * [generation] is bumped so an in-flight fetch or flush started under the old session is
     * discarded if it lands after this (the same guard [applyFetchedDoc]/[finishFlush] use for a
     * stale GET). Does not itself reassign [activeMemberKey] - the caller decides what bucket (and
     * whether [loaded]) comes next.
     */
    private suspend fun clearActiveMemberCacheLocked() {
        syncStateStore.clear(serverDocKey(activeMemberKey))
        syncStateStore.clear(dirtyKey(activeMemberKey))
        serverDocCache = null
        dirtyCache = DirtyEdits()
        generation += 1
        visibleFlow.value = AppSettingsWire()
    }

    /**
     * Reacts to [tokenStore]'s `tokenFlow` going null (sign-out or a 401 elsewhere in the app) as
     * soon as it happens, rather than waiting for the next getter call to notice via
     * [loadIfNeededLocked] - so an already-subscribed [observeUserPreferences]/[getAnalyticsConsent]
     * collector observes defaults right away, with no further getter call needed (card EMBIT-A5,
     * round 9). [loaded] is reset (not left true) so the next access still does a full reload -
     * e.g. picking up whatever was already cached in the [LOCAL_MEMBER_KEY] bucket from before
     * this member ever signed in - instead of short-circuiting on "nothing changed".
     */
    private suspend fun clearActiveMemberCacheOnSignOut() {
        mutex.withLock {
            if (!loaded || activeMemberKey == LOCAL_MEMBER_KEY) return@withLock
            clearActiveMemberCacheLocked()
            activeMemberKey = LOCAL_MEMBER_KEY
            loaded = false
        }
    }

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

    /** Kicks off a fetch in [scope] without ever blocking the caller - whether the cache is
     * already warm ([scheduleBackgroundRefresh]) or still empty ([scheduleInitialFetch]). Local-
     * only mode (no token) never makes a request either way. */
    private suspend fun refreshInBackground() {
        if (tokenStore.getToken() == null) return
        if (serverDocCache == null) scheduleInitialFetch() else scheduleBackgroundRefresh()
    }

    /**
     * There is no cached baseline yet, so (unlike [scheduleBackgroundRefresh]) there is nothing to
     * fall back on: discarding this fetch just because a local edit raced ahead of it and bumped
     * [generation] would leave [serverDocCache] empty forever. [applyInitialFetchedDoc] keeps it
     * regardless of [generation] - any edit recorded in the meantime is still merged on top via
     * the latest [dirtyCache] - and only discards it if the member switched or something else
     * (a flush, a concurrent fetch) already populated [serverDocCache] while this one was in
     * flight. Runs in [scope] rather than being awaited here, so neither [currentView] nor
     * [observeView] ever blocks on this fetch (card EMBIT-A5, round 9).
     */
    private suspend fun scheduleInitialFetch() {
        val memberAtStart = mutex.withLock { activeMemberKey }
        scope.launch {
            fetchFromServer().onSuccess { doc -> applyInitialFetchedDoc(doc, memberAtStart) }
        }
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
            val serverBaseline = serverDocCache ?: AppSettingsWire()
            val mutated = mutate(mergeServerWithDirty(serverBaseline, dirtyCache))
            // Diffs mutated against the true server baseline, not the dirty-merged view just
            // built above - see DirtyEdits.with (card EMBIT-A5, round 10 item 1).
            dirtyCache = dirtyCache.with(key, serverBaseline, mutated)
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
        val attempt = mutex.withLock {
            FlushAttempt(dirtyCache, generation, serverDocCache, activeMemberKey)
        }
        if (attempt.dirty.keys.isEmpty()) return Result.success(Unit)

        val baseline = attempt.cachedServer ?: fetchFromServer().getOrNull() ?: return Result.success(Unit)
        // Re-checked immediately before every putToServer - not only when a baseline fetch was
        // needed: a cached baseline still means this flush could have been queued behind another
        // (e.g. flushMutex) for long enough that the session changed without ever hitting the
        // network in between, so skipping this check there would PUT under a different member's
        // bearer than the one that made the edit (card EMBIT-A20, round 2 item 1).
        if (!stillCurrent(attempt)) return Result.success(Unit)
        val merged = mergeServerWithDirty(baseline, attempt.dirty)
        return when (val result = putToServer(merged.copy(updatedAt = baseline.updatedAt))) {
            is EmrgiResult.Success -> finishFlush(result.data, attempt.generation)
            is EmrgiResult.Failure ->
                if (result.error is EmrgiApiError.Conflict) retryFlushAfterConflict(attempt)
                else Result.success(Unit)
        }
    }

    private suspend fun retryFlushAfterConflict(attempt: FlushAttempt): Result<Unit> {
        val refetched = fetchFromServer().getOrNull() ?: return Result.success(Unit)
        // Same guard as the baseline GET above, for the 409 refetch's own network await.
        if (!stillCurrent(attempt)) return Result.success(Unit)
        val merged = mergeServerWithDirty(refetched, attempt.dirty)
        return when (val result = putToServer(merged.copy(updatedAt = refetched.updatedAt))) {
            is EmrgiResult.Success -> finishFlush(result.data, attempt.generation)
            is EmrgiResult.Failure -> Result.success(Unit)
        }
    }

    /**
     * True while neither a member switch nor another flush/fetch has moved past [attempt]'s
     * snapshot. [activeMemberKey] alone is not enough: it is only updated when something calls
     * [loadIfNeededLocked] (a getter) or the reactive [tokenStore] collector actually runs, and a
     * [kotlinx.coroutines.flow.StateFlow] conflates emissions that collector isn't actively
     * consuming - a sign-out immediately followed by a different member's sign-in can land here
     * with [activeMemberKey] never having noticed, even though the bearer has already moved on
     * (card EMBIT-A20). Re-deriving [memberKey] fresh - rather than trusting [activeMemberKey] -
     * re-reads [tokenStore] and [authRepository] live, so this binds every flush to the actual
     * session it started under regardless of whether that bookkeeping ever caught up. A
     * same-account bearer refresh still passes this check: [memberKey] hashes the stable account
     * uid, never the token string itself.
     */
    private suspend fun stillCurrent(attempt: FlushAttempt): Boolean =
        mutex.withLock {
            generation == attempt.generation &&
                activeMemberKey == attempt.memberKey &&
                memberKey() == attempt.memberKey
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
 * Snapshot of the state a flush ([EmrgiAppSettingsRepository.doFlush]/[EmrgiAppSettingsRepository.retryFlushAfterConflict])
 * started with, taken under [EmrgiAppSettingsRepository.mutex]. Re-checked ([EmrgiAppSettingsRepository.stillCurrent])
 * after every network await so a flush that raced a member switch (sign-out/401, or a different
 * member signing in) never reaches `putToServer` under the new member's bearer (card EMBIT-A5,
 * round 10 item 2). [stillCurrent] re-derives the live member key rather than trusting only
 * [EmrgiAppSettingsRepository.activeMemberKey]'s own bookkeeping, so this still holds even when a
 * conflated [kotlinx.coroutines.flow.StateFlow] emission hid the sign-out/sign-in from the
 * repository's reactive `tokenFlow` collector (card EMBIT-A20).
 */
private data class FlushAttempt(
    val dirty: DirtyEdits,
    val generation: Int,
    val cachedServer: AppSettingsWire?,
    val memberKey: String
)

/**
 * 64-bit FNV-1a, hex-encoded. Not cryptographic - only used to bucket an on-device cache per
 * account without ever persisting the account's Firebase uid itself in plain (unencrypted)
 * [SyncStateStore].
 */
private fun fnv1a64Hex(value: String): String {
    var hash = -3750763034362895579L // FNV offset basis
    for (byte in value.encodeToByteArray()) {
        hash = hash xor byte.toLong()
        hash *= 1099511628211L // FNV prime
    }
    return hash.toULong().toString(16)
}
