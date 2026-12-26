package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.FakeSyncStateStore
import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.EnergyProductType
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.models.UserPreferences
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Minimal [IAuthRepository] test double: only [getCurrentUser] matters for [EmrgiAppSettingsRepository]. */
private class FakeAuthRepository(var currentUser: User? = User(uid = "test-member")) : IAuthRepository {
    override fun observeAuthState(): Flow<AuthState> = MutableStateFlow(AuthState.Unauthenticated)
    override suspend fun startPhoneVerification(phoneE164: String): Result<Unit> = Result.success(Unit)
    override suspend fun confirmCode(code: String): AuthResult = AuthResult.Failure("not implemented")
    override suspend fun signInWithGoogle(idToken: String): AuthResult = AuthResult.Failure("not implemented")
    override suspend fun getIdToken(forceRefresh: Boolean): String? = null
    override suspend fun signOut(): Result<Unit> = Result.success(Unit)
    override fun continueLocalOnly() = Unit
    override suspend fun getCurrentUser(): User? = currentUser
    override suspend fun isSignedIn(): Boolean = currentUser != null
}

class EmrgiAppSettingsRepositoryTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))
    private val wireJson = Json { ignoreUnknownKeys = true }

    /**
     * Binds both the repository's own scope (the sign-in collector, plus any scheduled
     * baseline/background fetch) AND the Ktor [MockEngine]'s own request dispatch to this
     * [TestScope]'s [TestScope.testScheduler], via the same [StandardTestDispatcher] instance -
     * never `Dispatchers.Default`/`IO`/`Dispatchers.Unconfined`. That makes every one of those
     * steps advance only when a test calls [advanceUntilIdle] (see [drain] and [awaitBaseline]),
     * instead of racing a real dispatcher's wall-clock thread scheduling (card EMBIT-A21). This is
     * the single helper every test in this class builds its repository through, so there is no
     * per-test dispatcher wiring left to drift out of sync with it.
     */
    private fun TestScope.buildRepository(
        tokenStore: TokenStore = FakeTokenStore(initialToken = "token"),
        syncStateStore: FakeSyncStateStore = FakeSyncStateStore(),
        authRepository: IAuthRepository = FakeAuthRepository(),
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    ): EmrgiAppSettingsRepository {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = MockEngine(
            MockEngineConfig().apply {
                addHandler(handler)
                this.dispatcher = dispatcher
            }
        )
        return EmrgiAppSettingsRepository(
            apiClient = EmrgiApiClient(
                engine = engine,
                apiConfig = ApiConfig(baseUrl = "https://example.test"),
                tokenStore = tokenStore,
                signedOutSignal = DefaultSignedOutSignal()
            ),
            syncStateStore = syncStateStore,
            tokenStore = tokenStore,
            authRepository = authRepository,
            dispatcher = dispatcher
        )
    }

    private fun encode(doc: AppSettingsWire): String = wireJson.encodeToString(AppSettingsWire.serializer(), doc)

    private fun decodeBody(request: HttpRequestData): AppSettingsWire =
        wireJson.decodeFromString(
            AppSettingsWire.serializer(),
            (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        )

    /**
     * Runs [block] to completion against this [TestScope]'s own [TestScope.testScheduler]:
     * launches it as a child coroutine, drains the scheduler with [advanceUntilIdle], then joins
     * it. A repository write or flush that reaches the network suspends on that same scheduler
     * (see [buildRepository]) rather than a real dispatcher, so awaiting it directly from the test
     * body - without draining first - would hang forever; this is the one place that drives it
     * forward (card EMBIT-A21). Tests that need finer-grained control over interleaving (e.g. a
     * gate that must complete mid-flight) drive [advanceUntilIdle] themselves instead of using this.
     */
    private suspend fun TestScope.drain(block: suspend () -> Unit) {
        val job = launch { block() }
        advanceUntilIdle()
        job.join()
    }

    /**
     * Waits for the one real baseline fetch (document-level `updated_at` [updatedAt]) to land via
     * a live [EmrgiAppSettingsRepository.observeUserPreferences] collector, returning the matching
     * value. One-shot getters return immediately on an empty cache rather than blocking on the
     * network (card EMBIT-A5, round 9 item 2), so a test that needs a definite baseline in place
     * before it proceeds (e.g. before an edit it expects to flush against that exact baseline)
     * must wait for it explicitly instead of assuming the first getter call already blocked on it.
     * The fetch this collector's subscription kicks off suspends on this [TestScope]'s scheduler
     * (see [buildRepository]) rather than a real dispatcher, so - unlike a plain suspend await -
     * this drains the scheduler itself; nothing else in the test is left to drive that fetch
     * forward (card EMBIT-A21).
     */
    private fun TestScope.awaitBaseline(repository: EmrgiAppSettingsRepository, updatedAt: Long): UserPreferences {
        var captured: UserPreferences? = null
        val job = launch {
            repository.observeUserPreferences().collect {
                if (it.updatedAt == updatedAt && captured == null) captured = it
            }
        }
        advanceUntilIdle()
        job.cancel()
        return captured ?: error("baseline updatedAt=$updatedAt never observed")
    }

    // --- Round trips: one per document -----------------------------------------------------------

    @Test
    fun `sync settings round trip - GET then edit then PUT`() = runTest {
        // `serverState` tracks what a real server would hold, so that a background refresh
        // triggered by a *later* read (e.g. the final assertion below) can never look like a
        // stale overwrite - it always reflects the latest successful PUT, exactly like the
        // real backend would.
        var serverState = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = true), updatedAt = 10)
        val puts = mutableListOf<AppSettingsWire>()
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    val body = decodeBody(request)
                    puts.add(body)
                    serverState = body.copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }

        assertTrue(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
        drain { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) }

        assertEquals(1, puts.size)
        assertEquals(10L, puts[0].updatedAt)
        assertFalse(puts[0].sync.autoSyncEnabled)
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    @Test
    fun `user preferences round trip - GET then edit then PUT`() = runTest {
        var serverState = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 20)
        val puts = mutableListOf<AppSettingsWire>()
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    val body = decodeBody(request)
                    puts.add(body)
                    serverState = body.copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }

        assertEquals("ERCOT", awaitBaseline(repository, 20).location)
        drain { repository.updateLocation("PJM") }

        assertEquals(1, puts.size)
        assertEquals(20L, puts[0].updatedAt)
        assertEquals("PJM", puts[0].preferences.location)
        assertEquals("PJM", repository.getUserPreferences().getOrNull()!!.location)
    }

    @Test
    fun `participation settings round trip - GET then edit then PUT`() = runTest {
        var serverState = AppSettingsWire(vpp = ParticipationSettings(enabled = false), updatedAt = 30)
        val puts = mutableListOf<AppSettingsWire>()
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    val body = decodeBody(request)
                    puts.add(body)
                    serverState = body.copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }

        assertFalse(repository.getParticipationSettings().enabled)
        drain { repository.updateParticipationSettings(ParticipationSettings(enabled = true)) }

        assertEquals(1, puts.size)
        assertEquals(30L, puts[0].updatedAt)
        assertTrue(puts[0].vpp.enabled)
        assertTrue(repository.getParticipationSettings().enabled)
    }

    @Test
    fun `analytics consent round trip - GET then edit then PUT`() = runTest {
        var serverState = AppSettingsWire(analyticsConsent = AnalyticsConsent(analyticsEnabled = false), updatedAt = 40)
        val puts = mutableListOf<AppSettingsWire>()
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    val body = decodeBody(request)
                    puts.add(body)
                    serverState = body.copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }

        // Cache-first: the live collector's first emission is the (empty-cache) default; the
        // background fetch's result follows as the second, once the scheduler is drained.
        val emissions = mutableListOf<AnalyticsConsent>()
        val job = launch {
            repository.getAnalyticsConsent().collect { emissions.add(it) }
        }
        advanceUntilIdle()
        assertEquals(2, emissions.size)
        assertFalse(emissions.last().analyticsEnabled)

        drain { repository.updateAnalyticsConsent(AnalyticsConsent(analyticsEnabled = true)) }

        assertEquals(1, puts.size)
        assertEquals(40L, puts[0].updatedAt)
        assertTrue(puts[0].analyticsConsent.analyticsEnabled)
        assertTrue(emissions.last().analyticsEnabled)
        job.cancel()
    }

    // --- 409 merge-and-retry-once ------------------------------------------------------------------

    @Test
    fun `a 409 refetches and merges before retrying once - no second 409`() = runTest {
        val initialDoc = AppSettingsWire(updatedAt = 1)
        // Another device changed `preferences` while this one was offline and changed `sync`.
        val serverAfterOtherDeviceEdit = initialDoc.copy(
            preferences = UserPreferencesWire(location = "PJM"),
            updatedAt = 2
        )
        // `serverState` tracks what a real server would hold at any point, so a background
        // refresh triggered by a *later* read (the final assertions below) always reflects the
        // latest accepted PUT rather than an artificially frozen "mid-conflict" snapshot.
        var serverState = initialDoc
        var putCount = 0
        var getCount = 0
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> {
                    getCount++
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                HttpMethod.Put -> {
                    putCount++
                    val body = decodeBody(request)
                    if (putCount == 1) {
                        // Simulate the other device's commit landing right as our (stale) PUT arrives.
                        serverState = serverAfterOtherDeviceEdit
                        respond("conflict", HttpStatusCode.Conflict)
                    } else {
                        assertEquals(2L, body.updatedAt)
                        assertEquals("PJM", body.preferences.location, "server's concurrent change survives")
                        assertFalse(body.sync.autoSyncEnabled, "this device's own change survives")
                        serverState = body.copy(updatedAt = 3)
                        respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                    }
                }
                else -> error("unexpected ${request.method}")
            }
        }

        awaitBaseline(repository, 1) // warms the cache with initialDoc (updatedAt = 1)
        drain { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) }

        assertEquals(2, putCount, "one conflicting PUT, one successful retry")
        assertEquals(2, getCount, "the initial warm-up GET, plus one refetch after the 409")
        assertEquals("PJM", repository.getUserPreferences().getOrNull()!!.location)
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    // --- Local-only mode: never touches the network -------------------------------------------------

    @Test
    fun `local-only mode never makes an http request`() = runTest {
        var requestCount = 0
        val repository = buildRepository(tokenStore = FakeTokenStore(initialToken = null)) {
            requestCount++
            respond("", HttpStatusCode.OK)
        }

        repository.getUserPreferences()
        repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false))
        repository.getParticipationSettings()
        repository.updateParticipationSettings(ParticipationSettings(enabled = true))
        repository.getAnalyticsConsent().first()
        repository.updateAnalyticsConsent(AnalyticsConsent(analyticsEnabled = false))
        repository.retryPendingWrites()

        assertEquals(0, requestCount)
    }

    // --- Offline reads: cache is served instead of throwing -----------------------------------------

    @Test
    fun `a network error on GET serves the warm cache instead of throwing`() = runTest {
        var online = true
        val serverDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = false), updatedAt = 5)
        val repository = buildRepository {
            if (online) respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
            else throw IllegalStateException("connection refused")
        }

        awaitBaseline(repository, 5) // warms the cache
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)

        online = false
        val stillCached = repository.getSyncSettings()

        assertTrue(stillCached.isSuccess)
        assertFalse(stillCached.getOrNull()!!.autoSyncEnabled)
    }

    // --- observeUserPreferences(): a live Flow ------------------------------------------------------

    @Test
    fun `observeUserPreferences emits again after a local save`() = runTest {
        var serverState = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 1)
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    serverState = decodeBody(request).copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        // Warms the cache (and visibleFlow) with the server's value *before* the collector below
        // starts, so its first emission can never race the warm-up fetch itself - it is guaranteed
        // to see "ERCOT" the instant it subscribes, exactly like a real cold `observeView()` start.
        awaitBaseline(repository, 1)
        val emissions = mutableListOf<UserPreferences>()
        val job = launch { repository.observeUserPreferences().collect { emissions.add(it) } }
        advanceUntilIdle()

        drain { repository.updateLocation("PJM") }

        job.cancel()
        assertTrue(emissions.size >= 2, "expected at least the server value and the edited value, got $emissions")
        assertEquals("ERCOT", emissions.first().location)
        assertEquals("PJM", emissions.last().location)
    }

    // --- Offline-first writes: cached, dirty, retried on the next sync run --------------------------

    @Test
    fun `an offline write is cached as dirty and flushed exactly once on recovery`() = runTest {
        var online = false
        var putCount = 0
        var serverState = AppSettingsWire(updatedAt = 10)
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    if (!online) throw IllegalStateException("offline")
                    putCount++
                    serverState = decodeBody(request).copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        awaitBaseline(repository, 10) // warms the cache so the later flush needs no baseline fetch

        drain { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) } // PUT attempted, fails (offline)
        assertEquals(0, putCount)

        online = true
        drain { repository.retryPendingWrites() }

        assertEquals(1, putCount, "exactly one PUT once the network recovers")
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    @Test
    fun `local-only edits merge into the fetched server document on sign-in`() = runTest {
        // Distinct from every default so the assertions below can tell "server's real value"
        // apart from "an all-defaults document".
        val serverDoc = AppSettingsWire(
            sync = SyncSettings(syncOnWifiOnly = false),
            preferences = UserPreferencesWire(location = "ERCOT"),
            updatedAt = 42
        )
        var putCount = 0
        val tokenStore = FakeTokenStore(initialToken = null)
        val repository = buildRepository(tokenStore = tokenStore) { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    putCount++
                    val body = decodeBody(request)
                    assertEquals(42L, body.updatedAt, "the server's updated_at, never 0")
                    assertFalse(body.sync.syncOnWifiOnly, "server's untouched sync key survives")
                    assertEquals("ERCOT", body.preferences.location, "server's untouched preferences key survives")
                    assertTrue(body.vpp.enabled, "this device's local-only edit is included")
                    respond(encode(body.copy(updatedAt = 43)), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }

        // A local-only edit, made before ever signing in: no network at all.
        repository.updateParticipationSettings(ParticipationSettings(enabled = true))

        tokenStore.saveToken("token") // sign in
        drain { repository.retryPendingWrites() }

        assertEquals(1, putCount)
    }

    // --- Dirty edits are tracked per field, not as whole section snapshots --------------------------

    @Test
    fun `a local-only theme edit merges with the server's other preference fields on sign-in`() =
        runTest {
            var serverState = AppSettingsWire(
                preferences = UserPreferencesWire(location = "CAISO", notificationsEnabled = false),
                updatedAt = 7
            )
            var putCount = 0
            val tokenStore = FakeTokenStore(initialToken = null)
            val repository = buildRepository(tokenStore = tokenStore) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> {
                        putCount++
                        val body = decodeBody(request)
                        assertEquals("CAISO", body.preferences.location, "server's untouched location survives")
                        assertEquals("dark", body.preferences.theme, "this device's local-only theme edit is included")
                        assertFalse(body.preferences.notificationsEnabled, "server's untouched notifications setting survives")
                        serverState = body.copy(updatedAt = serverState.updatedAt + 1)
                        respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            // Fresh install, before ever signing in: a local-only edit touches only `theme`.
            repository.updateTheme("dark")

            tokenStore.saveToken("token") // sign in: baseline fetch reveals the server's real document
            drain { repository.retryPendingWrites() }

            assertEquals(1, putCount)
            assertEquals("CAISO", repository.getUserPreferences().getOrNull()!!.location)
            assertEquals("dark", repository.getUserPreferences().getOrNull()!!.theme)
        }

    @Test
    fun `a 409 within the same section merges per field, keeping both devices changes`() =
        runTest {
            val initialDoc = AppSettingsWire(
                preferences = UserPreferencesWire(theme = "system", notificationsEnabled = true),
                updatedAt = 1
            )
            // The other device changed `notificationsEnabled`; this device (below) changes `theme` -
            // both are fields of the same `preferences` section.
            val serverAfterOtherDeviceEdit = initialDoc.copy(
                preferences = initialDoc.preferences.copy(notificationsEnabled = false),
                updatedAt = 2
            )
            var serverState = initialDoc
            var putCount = 0
            var getCount = 0
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        getCount++
                        respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                    }
                    HttpMethod.Put -> {
                        putCount++
                        val body = decodeBody(request)
                        if (putCount == 1) {
                            // Simulate the other device's commit landing right as our (stale) PUT arrives.
                            serverState = serverAfterOtherDeviceEdit
                            respond("conflict", HttpStatusCode.Conflict)
                        } else {
                            assertEquals(2L, body.updatedAt)
                            assertFalse(body.preferences.notificationsEnabled, "other device's field survives")
                            assertEquals("dark", body.preferences.theme, "this device's own field survives")
                            serverState = body.copy(updatedAt = 3)
                            respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                        }
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            awaitBaseline(repository, 1) // warms the cache with initialDoc (updatedAt = 1)
            drain { repository.updateTheme("dark") }

            assertEquals(2, putCount, "one conflicting PUT, one successful retry - no second 409")
            // The warm-up GET, plus the refetch after the 409 - two in total. updateTheme builds
            // its patch directly from the field it touches, so it never needs its own read.
            assertEquals(2, getCount)
            assertFalse(repository.getUserPreferences().getOrNull()!!.notificationsEnabled)
            assertEquals("dark", repository.getUserPreferences().getOrNull()!!.theme)
        }

    // --- Dirty edits are explicit field SETs, not value diffs against a baseline --------------------

    @Test
    fun `theme set to the default value in local-only mode survives a later server value`() =
        runTest {
            // "system" is UserPreferencesWire's own default for `theme` - chosen deliberately so a
            // diff-against-baseline implementation would (wrongly) see "no change" and drop the edit.
            val serverDoc = AppSettingsWire(preferences = UserPreferencesWire(theme = "dark", location = "PJM"), updatedAt = 5)
            val tokenStore = FakeTokenStore(initialToken = null)
            val repository = buildRepository(tokenStore = tokenStore) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> respond(encode(decodeBody(request).copy(updatedAt = 6)), HttpStatusCode.OK, jsonHeaders)
                    else -> error("unexpected ${request.method}")
                }
            }

            // Local-only edit, before ever signing in: explicitly sets `theme` to its own default.
            // No network at all in local-only mode, so this (and the read right after it) never
            // touches the repository's own scope or the engine - no advanceUntilIdle() needed yet.
            repository.updateTheme("system")
            assertEquals("system", repository.getUserPreferences().getOrNull()!!.theme)

            tokenStore.saveToken("token") // sign in: reveals the server's real document (theme = dark)

            // retryPendingWrites() now crosses onto the repository's own scope (the sign-in
            // collector's bookkeeping) and the engine's dispatch (the baseline GET, then the PUT) -
            // both bound to this test's own testScheduler (see buildRepository), so draining is the
            // only thing that ever moves those steps forward, instead of a real dispatcher racing
            // the test under CPU load (card EMBIT-A21).
            drain { repository.retryPendingWrites() }

            val afterSignIn = repository.getUserPreferences().getOrNull()!!
            assertEquals("system", afterSignIn.theme, "the explicit local edit survives even though it equals the default")
            assertEquals("PJM", afterSignIn.location, "the server's untouched field still applies")
        }

    @Test
    fun `updateTheme never marks the untouched location field as locally edited`() =
        runTest {
            val initialDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "CAISO", theme = "system"), updatedAt = 1)
            // The other device changes `location` - a sibling field in the same `preferences`
            // section - while this device's own PUT (for `theme` only) is in flight.
            val serverAfterOtherDeviceEdit = initialDoc.copy(
                preferences = initialDoc.preferences.copy(location = "ERCOT"),
                updatedAt = 2
            )
            var serverState = initialDoc
            var putCount = 0
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> {
                        putCount++
                        val body = decodeBody(request)
                        if (putCount == 1) {
                            serverState = serverAfterOtherDeviceEdit
                            respond("conflict", HttpStatusCode.Conflict)
                        } else {
                            assertEquals("ERCOT", body.preferences.location, "the other device's change to the untouched field survives")
                            assertEquals("dark", body.preferences.theme, "this device's own edit survives")
                            serverState = body.copy(updatedAt = 3)
                            respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                        }
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            awaitBaseline(repository, 1) // warms the cache with initialDoc
            drain { repository.updateTheme("dark") } // touches only `theme`

            assertEquals(2, putCount, "one conflicting PUT, one successful retry - no second 409")
            val after = repository.getUserPreferences().getOrNull()!!
            // If updateTheme had wrongly marked `location` dirty too, the merge after the refetch
            // would have kept this device's stale "CAISO" instead of the other device's "ERCOT".
            assertEquals("ERCOT", after.location, "never locally dirtied, so the other device's change applies")
            assertEquals("dark", after.theme)
        }

    // --- Race: a slow background refresh must not clobber a newer local edit ------------------------

    @Test
    fun `a slow background refresh never clobbers a newer local edit`() = runTest {
        val initialDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = true), updatedAt = 1)
        val staleRefetch = initialDoc.copy(sync = SyncSettings(autoSyncEnabled = false), updatedAt = 2)
        val gate = CompletableDeferred<Unit>()
        // Signals that the background refresh's GET has actually reached the engine, so the test
        // never has to guess how long that (fire-and-forget) coroutine takes to get scheduled.
        val reachedSecondGet = CompletableDeferred<Unit>()
        var getCount = 0
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> {
                    getCount++
                    if (getCount == 2) {
                        // Only the specific, deliberately-delayed background refresh is stale;
                        // nothing ever actually changed on the server (every PUT in this test
                        // fails), so a 3rd+ GET must see the same real, unchanged document - not
                        // this frozen "mid-flight" snapshot.
                        reachedSecondGet.complete(Unit)
                        gate.await()
                        respond(encode(staleRefetch), HttpStatusCode.OK, jsonHeaders)
                    } else {
                        respond(encode(initialDoc), HttpStatusCode.OK, jsonHeaders)
                    }
                }
                HttpMethod.Put -> throw IllegalStateException("offline for this test")
                else -> error("unexpected ${request.method}")
            }
        }

        awaitBaseline(repository, 1) // GET #1: warms the cache
        repository.getParticipationSettings() // kicks off a background refresh (GET #2) in the repository's own scope
        advanceUntilIdle() // drains that refresh up to its own gate.await() inside the mock engine's handler
        reachedSecondGet.await()
        assertEquals(2, getCount)

        // A newer local edit races ahead of that slow refresh; the PUT it triggers fails
        // (offline), so the edit stays dirty.
        drain { repository.updateParticipationSettings(ParticipationSettings(enabled = true)) }

        gate.complete(Unit) // let the stale GET #2 resolve now
        advanceUntilIdle()

        assertTrue(repository.getParticipationSettings().enabled, "the newer edit must survive")
        assertTrue(
            repository.getSyncSettings().getOrNull()!!.autoSyncEnabled,
            "the stale refetch's sync value must never have overwritten the cache"
        )
    }

    @Test
    fun `an edit during the initial GET is merged over the fetched baseline, not discarded`() =
        runTest {
            // Differs from the default (true) so a result of "false" can only have come from this
            // response - never from an empty/defaulted cache.
            val serverDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = false, maxBatchSize = 250), updatedAt = 5)
            val gate = CompletableDeferred<Unit>()
            var getCount = 0
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        getCount++
                        if (getCount == 1) gate.await() // the very first GET: no cached baseline yet
                        respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    }
                    HttpMethod.Put -> throw IllegalStateException("offline for this test") // the edit stays dirty
                    else -> error("unexpected ${request.method}")
                }
            }

            // Triggers the gated initial fetch in the repository's own scope (card EMBIT-A5, round
            // 9 item 2: this call itself returns immediately, it no longer parks on the network) -
            // draining now runs that fetch forward until it parks on the gate above.
            val job = launch { repository.getSyncSettings() }
            advanceUntilIdle()

            // Races ahead of that in-flight fetch; its own flush attempt fetches its own baseline
            // (the gated fetch above has no cached baseline yet to share) and then fails to PUT
            // (offline), so the edit stays dirty rather than being committed.
            drain { repository.saveSyncSettings(SyncSettings(maxBatchSize = 5)) }

            gate.complete(Unit) // the initial GET resolves after the edit bumped the generation
            advanceUntilIdle()
            job.join()
            awaitBaseline(repository, 5) // waits for that fetch to actually land in the cache

            val result = repository.getSyncSettings().getOrNull()!!
            assertFalse(result.autoSyncEnabled, "the fetched baseline must be kept, not discarded")
            assertEquals(5, result.maxBatchSize, "the dirty edit made during the fetch must still be merged on top")
        }

    // --- Flush atomicity ------------------------------------------------------------------------

    @Test
    fun `overlapping flush attempts never both PUT - the second finds nothing left dirty`() = runTest {
        var serverState = AppSettingsWire(updatedAt = 1)
        var putCount = 0
        val putGate = CompletableDeferred<Unit>()
        val repository = buildRepository { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    putCount++
                    putGate.await() // holds the first flush's PUT in flight so a second can race it
                    serverState = decodeBody(request).copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        repository.getSyncSettings() // warms the cache
        advanceUntilIdle() // lets that background fetch land before the flushes below race

        val job1 = launch { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) }
        // job1's PUT is now parked on putGate; a second, overlapping flush attempt must not race it.
        val job2 = launch { repository.retryPendingWrites() }
        advanceUntilIdle() // drives job1's PUT up to putGate.await(); job2 then queues behind flushMutex

        putGate.complete(Unit)
        advanceUntilIdle()
        job1.join()
        job2.join()

        assertEquals(1, putCount, "the second overlapping flush must wait, then find nothing left dirty")
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    @Test
    fun `a committed flush bumps the generation so a late GET is discarded`() =
        runTest {
            val initialDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = true), updatedAt = 1)
            var online = false
            var serverState = initialDoc
            val gate = CompletableDeferred<Unit>()
            val reachedSecondGet = CompletableDeferred<Unit>()
            var getCount = 0
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        getCount++
                        if (getCount == 2) {
                            reachedSecondGet.complete(Unit)
                            gate.await()
                            respond(encode(initialDoc), HttpStatusCode.OK, jsonHeaders) // stale: predates the PUT below
                        } else {
                            respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                        }
                    }
                    HttpMethod.Put -> {
                        if (!online) throw IllegalStateException("offline")
                        serverState = decodeBody(request).copy(updatedAt = serverState.updatedAt + 1)
                        respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            awaitBaseline(repository, 1) // GET #1: warms the cache
            drain { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) } // offline: PUT fails, stays dirty

            repository.getSyncSettings() // GET #2: captures the dirty edit's generation, then is delayed
            advanceUntilIdle() // drives that background refresh up to its own gate.await()
            reachedSecondGet.await()

            online = true
            drain { repository.retryPendingWrites() } // the dirty edit's PUT now succeeds and commits

            gate.complete(Unit) // the stale GET #2 - captured before this commit - lands late
            advanceUntilIdle()

            assertFalse(
                repository.getSyncSettings().getOrNull()!!.autoSyncEnabled,
                "the committed flush must survive a GET that started before it but resolves after it"
            )
        }

    // --- Cache-first reads: even an empty cache emits before the network replies ------------------

    @Test
    fun `observeUserPreferences emits defaults immediately, then the delayed fetch`() =
        runTest {
            val serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 9)
            val gate = CompletableDeferred<Unit>()
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        gate.await() // delay the response so the first emission can be observed before it
                        respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            val emissions = mutableListOf<UserPreferences>()
            val job = launch {
                repository.observeUserPreferences().collect { emissions.add(it) }
            }
            advanceUntilIdle() // runs the collector up to its first emission, and the fetch up to its own gate

            assertEquals(1, emissions.size, "the first emission must land before the network reply")
            assertEquals("CAISO_NORTH", emissions.first().location, "defaults, since the cache is empty and the fetch hasn't resolved yet")

            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(2, emissions.size)
            assertEquals("ERCOT", emissions.last().location)
            job.cancel()
        }

    @Test
    fun `an empty cache's first emission still includes a dirty local edit`() = runTest {
        val serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 9)
        val gate = CompletableDeferred<Unit>()
        val tokenStore = FakeTokenStore(initialToken = null) // local-only, for the dirty edit below
        val syncStateStore = FakeSyncStateStore()
        val handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { request ->
            when (request.method) {
                HttpMethod.Get -> {
                    gate.await()
                    respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                }
                HttpMethod.Put -> respond(encode(decodeBody(request).copy(updatedAt = 10)), HttpStatusCode.OK, jsonHeaders)
                else -> error("unexpected ${request.method}")
            }
        }
        val warmUp = buildRepository(tokenStore = tokenStore, syncStateStore = syncStateStore, handler = handler)
        warmUp.updateTheme("dark") // local-only edit, cached as dirty - no network at all

        tokenStore.saveToken("token") // sign in
        // A fresh repository instance, as a real cold app-restart would create, reading the same cache.
        val repository = buildRepository(tokenStore = tokenStore, syncStateStore = syncStateStore, handler = handler)

        val emissions = mutableListOf<UserPreferences>()
        val job = launch {
            repository.observeUserPreferences().collect { emissions.add(it) }
        }
        advanceUntilIdle()

        assertEquals(1, emissions.size)
        assertEquals("dark", emissions.first().theme, "the dirty local edit applies even before the baseline fetch resolves")
        assertEquals("CAISO_NORTH", emissions.first().location, "still the default - the baseline hasn't been fetched yet")

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, emissions.size)
        assertEquals("ERCOT", emissions.last().location)
        assertEquals("dark", emissions.last().theme, "the local edit still wins over the server's fetched value")
        job.cancel()
    }

    // --- Cache is scoped per member: signing out must never leak into the next sign-in -----------

    @Test
    fun `member B's first read and first PUT never carry member A's cached data`() =
        runTest {
            var serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 5)
            val puts = mutableListOf<AppSettingsWire>()
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val authRepository = FakeAuthRepository(currentUser = User(uid = "member-a"))
            val syncStateStore = FakeSyncStateStore()
            val repository = buildRepository(
                tokenStore = tokenStore,
                syncStateStore = syncStateStore,
                authRepository = authRepository
            ) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> {
                        val body = decodeBody(request)
                        puts.add(body)
                        serverDoc = body.copy(updatedAt = serverDoc.updatedAt + 1)
                        respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            // Member A reads and caches their own settings.
            assertEquals("ERCOT", awaitBaseline(repository, 5).location)

            // Member A signs out; member B signs in on the same device - the server now answers
            // with B's own document (a different location, a lower updated_at).
            tokenStore.clear()
            serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "PJM"), updatedAt = 1)
            authRepository.currentUser = User(uid = "member-b")
            tokenStore.saveToken("member-b-token")

            // B's own read must reflect B's document, never A's cached "ERCOT".
            assertEquals("PJM", awaitBaseline(repository, 1).location)

            drain { repository.updateLocation("CAISO") }

            assertEquals(1, puts.size)
            assertEquals(1L, puts[0].updatedAt, "B's own baseline, never A's")
            assertEquals("CAISO", puts[0].preferences.location, "B's own edit, never any trace of A's data")
        }

    @Test
    fun `a 401 clears the signed-out member's cache the same way an explicit sign-out does`() =
        runTest {
            val memberADoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 5)
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val syncStateStore = FakeSyncStateStore()
            val repository = buildRepository(tokenStore = tokenStore, syncStateStore = syncStateStore) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(memberADoc), HttpStatusCode.OK, jsonHeaders)
                    else -> error("unexpected ${request.method}")
                }
            }
            assertEquals("ERCOT", awaitBaseline(repository, 5).location)

            // A 401 elsewhere in the app clears the bearer exactly like an explicit sign-out.
            tokenStore.clear()

            assertEquals(
                "CAISO_NORTH",
                repository.getUserPreferences().getOrNull()!!.location,
                "the signed-out member's cache must not survive as the local-only view"
            )
        }

    // --- ROUND 9 ITEM 1: memberKey is a stable account identity, never the bearer -------------------

    @Test
    fun `a bearer refresh for the same account keeps the same cache bucket`() =
        runTest {
            val serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 7)
            val tokenStore = FakeTokenStore(initialToken = "token-v1")
            val authRepository = FakeAuthRepository(currentUser = User(uid = "stable-uid"))
            val repository = buildRepository(tokenStore = tokenStore, authRepository = authRepository) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> throw IllegalStateException("offline for this test") // the edit stays dirty
                    else -> error("unexpected ${request.method}")
                }
            }

            awaitBaseline(repository, 7) // warms the cache with the server baseline
            drain { repository.updateTheme("dark") } // PUT fails (offline): stays dirty

            // The bearer is refreshed (same signed-in account, new token value) - this must stay
            // the same cache bucket: bucketing by a hash of the bearer itself would look like a
            // member switch here and wipe both the cached baseline and the pending edit.
            tokenStore.saveToken("token-v2")

            val afterRefresh = repository.getUserPreferences().getOrNull()!!
            assertEquals("ERCOT", afterRefresh.location, "the cached baseline must survive a bearer refresh")
            assertEquals("dark", afterRefresh.theme, "the pending dirty edit must survive a bearer refresh")
        }

    // --- ROUND 9 ITEM 2: one-shot getters never block on the network --------------------------------

    @Test
    fun `one-shot getters return immediately on an empty cache, the fetch runs in the background`() =
        runTest {
            val serverDoc = AppSettingsWire(
                sync = SyncSettings(autoSyncEnabled = false),
                vpp = ParticipationSettings(enabled = true),
                updatedAt = 9
            )
            val gate = CompletableDeferred<Unit>()
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        gate.await() // never resolves until this test lets it - a blocking getter would hang here
                        respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            assertEquals(
                "CAISO_NORTH",
                repository.getUserPreferences().getOrNull()!!.location,
                "the unverified default, not the gated fetch's value"
            )
            assertTrue(
                repository.getSyncSettings().getOrNull()!!.autoSyncEnabled,
                "the default (true), not the gated fetch's false"
            )
            assertFalse(
                repository.getParticipationSettings().enabled,
                "the default (false), not the gated fetch's true"
            )

            gate.complete(Unit)
        }

    // --- ROUND 9 ITEM 3: a cleared token resets live state immediately -------------------------------

    @Test
    fun `a cleared token resets an already-subscribed collector immediately, with no further getter call`() =
        runTest {
            val memberDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 5)
            val tokenStore = FakeTokenStore(initialToken = "member-token")
            // Bound to a short local name: this test's name is long enough that the default
            // "repository" binding pushes the synthetic lambda .class filename past the eCryptfs
            // home directory's encrypted-filename length limit (see EMBIT-A21).
            val repo = buildRepository(tokenStore = tokenStore) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(memberDoc), HttpStatusCode.OK, jsonHeaders)
                    else -> error("unexpected ${request.method}")
                }
            }

            val emissions = mutableListOf<UserPreferences>()
            val job = launch {
                repo.observeUserPreferences().collect { emissions.add(it) }
            }
            advanceUntilIdle() // runs the collector's first emission, and the baseline fetch to completion
            assertTrue(emissions.any { it.location == "ERCOT" }, "expected the baseline to land, got $emissions")

            tokenStore.clear() // sign-out / 401 elsewhere in the app - no getter call follows
            advanceUntilIdle() // lets the repository's own tokenFlow collector react, with no getter call

            assertEquals(
                "CAISO_NORTH",
                emissions.last().location,
                "the already-subscribed collector must observe defaults immediately, without any getter call"
            )
            job.cancel()
        }

    // --- ROUND 9 ITEM 4: observeView's initial GET keeps the baseline despite a racing local edit ----

    @Test
    fun `observeView keeps the initial baseline when a local edit races ahead of it`() =
        runTest {
            val serverDoc = AppSettingsWire(
                preferences = UserPreferencesWire(location = "ERCOT", notificationsEnabled = false),
                updatedAt = 5
            )
            val gate = CompletableDeferred<Unit>()
            var getCount = 0
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        getCount++
                        if (getCount == 1) gate.await() // the very first GET: no cached baseline yet
                        respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    }
                    HttpMethod.Put -> throw IllegalStateException("offline for this test") // the edit stays dirty
                    else -> error("unexpected ${request.method}")
                }
            }

            val emissions = mutableListOf<UserPreferences>()
            val job = launch {
                repository.observeUserPreferences().collect { emissions.add(it) }
            }
            advanceUntilIdle() // runs the collector to its first emission, and the initial fetch up to its gate
            assertEquals(1, emissions.size, "the first emission (defaults) must land before the network reply")

            // Races ahead of the in-flight initial fetch (started by observeView's subscribe
            // above); its own flush attempt gets a baseline from the second (ungated) GET and then
            // fails to PUT (offline), so the edit stays dirty rather than being committed.
            drain { repository.updateTheme("dark") }

            gate.complete(Unit) // the initial GET resolves after the edit bumped the generation
            advanceUntilIdle()
            job.cancel()

            val afterBaseline = emissions.last()
            assertEquals("ERCOT", afterBaseline.location, "the fetched baseline must be kept, not discarded")
            assertFalse(afterBaseline.notificationsEnabled, "another untouched server field must also survive")
            assertEquals("dark", afterBaseline.theme, "the dirty edit made during the fetch must still be merged on top")
        }

    // --- ROUND 10 ITEM 1: reverting an unsynced edit un-dirties the field --------------------------

    @Test
    fun `reverting an edit before any flush lets a concurrent server change for that field win`() =
        runTest {
            val initialDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = true, maxBatchSize = 50), updatedAt = 1)
            // Another device turns autoSyncEnabled off while this device is offline, editing the
            // exact same field twice - true -> false, then back to true - before ever flushing.
            val serverAfterOtherDeviceEdit = initialDoc.copy(
                sync = initialDoc.sync.copy(autoSyncEnabled = false),
                updatedAt = 2
            )
            var serverState = initialDoc
            var online = false
            var putCount = 0
            var lastPutBody: AppSettingsWire? = null
            val repository = buildRepository { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> {
                        if (!online) throw IllegalStateException("offline for this test")
                        putCount++
                        val body = decodeBody(request)
                        if (putCount == 1) {
                            // Simulate the other device's commit landing right as our (stale) PUT arrives.
                            serverState = serverAfterOtherDeviceEdit
                            respond("conflict", HttpStatusCode.Conflict)
                        } else {
                            lastPutBody = body
                            serverState = body.copy(updatedAt = 3)
                            respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                        }
                    }
                    else -> error("unexpected ${request.method}")
                }
            }
            awaitBaseline(repository, 1) // warms the cache with the true baseline (autoSyncEnabled = true)

            drain { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false, maxBatchSize = 50)) } // offline: stays dirty
            // Reverted back to the original baseline value, still before any flush ever succeeded.
            drain { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = true, maxBatchSize = 50)) }

            online = true
            drain { repository.retryPendingWrites() } // 1st PUT -> 409 (the other device's concurrent change), refetch, 2nd PUT

            assertEquals(2, putCount, "one conflicting PUT, one successful retry")
            assertFalse(
                lastPutBody!!.sync.autoSyncEnabled,
                "the other device's concurrent change must win - this field was never actually left dirty " +
                    "once the edit reverted back to its own baseline value"
            )
        }

    // --- ROUND 10 ITEM 2: a flush never writes under a different account's bearer ------------------

    @Test
    fun `a flush aborts without ever PUTting once the member switches mid-flight`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val authRepository = FakeAuthRepository(currentUser = User(uid = "member-a"))
            val syncStateStore = FakeSyncStateStore()
            var putCount = 0
            val gate = CompletableDeferred<Unit>()
            val reachedGet = CompletableDeferred<Unit>()
            val repository = buildRepository(
                tokenStore = tokenStore,
                syncStateStore = syncStateStore,
                authRepository = authRepository
            ) { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        reachedGet.complete(Unit)
                        gate.await() // delays member A's baseline GET, triggered by the flush below
                        respond(encode(AppSettingsWire(updatedAt = 1)), HttpStatusCode.OK, jsonHeaders)
                    }
                    HttpMethod.Put -> {
                        putCount++
                        respond(encode(decodeBody(request).copy(updatedAt = 2)), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            // Member A edits with no baseline cached yet, so the flush this triggers must fetch
            // one - that fetch is the gated GET above; draining runs it forward until it parks on
            // the gate, inside the mock engine's own (scheduler-bound) request dispatch.
            val editJob = launch { repository.updateTheme("dark") }
            advanceUntilIdle()
            reachedGet.await()

            // B signs in before A's delayed baseline GET resolves.
            tokenStore.clear()
            authRepository.currentUser = User(uid = "member-b")
            tokenStore.saveToken("member-b-token")
            // Forces the member-switch bookkeeping (the generation bump) to run synchronously in
            // this test's own coroutine, rather than racing the reactive sign-out listener's own
            // (unspecified) timing - it needs neither mutex A's flush is still holding, so it
            // cannot deadlock against A's gated GET.
            repository.getUserPreferences()

            gate.complete(Unit) // A's delayed GET now lands, after the member switch
            advanceUntilIdle()
            editJob.join()

            assertEquals(0, putCount, "A's flush must abort once the member switched mid-flight")
            assertEquals(
                "system",
                repository.getUserPreferences().getOrNull()!!.theme,
                "B's cache must hold none of A's edit"
            )
        }

    // --- EMBIT-A20: a flush is bound to the bearer it started under, not just activeMemberKey -----

    @Test
    fun `a flush never PUTs under a different member's bearer even when tokenFlow conflates the switch`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val authRepository = FakeAuthRepository(currentUser = User(uid = "member-a"))
            val syncStateStore = FakeSyncStateStore()
            var putCount = 0
            val gate = CompletableDeferred<Unit>()
            val reachedGet = CompletableDeferred<Unit>()
            // Bound to a short local name: this test's name is long enough that the default
            // "repository" binding pushes the synthetic lambda .class filename past the eCryptfs
            // home directory's encrypted-filename length limit (see EMBIT-A21).
            val repo = buildRepository(
                tokenStore = tokenStore,
                syncStateStore = syncStateStore,
                authRepository = authRepository
            ) { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        reachedGet.complete(Unit)
                        gate.await() // delays member A's baseline GET, triggered by the flush below
                        respond(encode(AppSettingsWire(updatedAt = 1)), HttpStatusCode.OK, jsonHeaders)
                    }
                    HttpMethod.Put -> {
                        putCount++
                        respond(encode(decodeBody(request).copy(updatedAt = 2)), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            // Member A edits with no baseline cached yet, so the flush this triggers must fetch
            // one - that fetch is the gated GET above. Draining it (below) only advances that
            // fetch itself; the repository's own tokenFlow collector (bound to the same
            // scheduler) still never gets a chance to react to the switch, since this test
            // deliberately never advances the scheduler again until after that switch.
            val editJob = launch { repo.updateTheme("dark") }
            advanceUntilIdle()
            reachedGet.await()

            // B signs in before A's delayed baseline GET resolves, and before the repository's
            // tokenFlow collector ever gets a chance to react (no advanceUntilIdle() call here) -
            // a StateFlow being conflated, it would only ever observe the latest value (B's
            // token), never the intermediate null, if it ran at all before this point.
            tokenStore.clear()
            authRepository.currentUser = User(uid = "member-b")
            tokenStore.saveToken("member-b-token")

            gate.complete(Unit) // A's delayed GET now lands, after the (conflated) member switch
            advanceUntilIdle()
            editJob.join()

            assertEquals(0, putCount, "A's flush must abort - its bearer no longer matches once B signed in")
            assertEquals(
                "system",
                repo.getUserPreferences().getOrNull()!!.theme,
                "B's view must hold none of A's edit, even though the tokenFlow collector never observed the intermediate null"
            )
        }

    // --- EMBIT-A20: the reactive tokenFlow collector itself also catches a conflated switch --------

    @Test
    fun `an already-subscribed collector resets on a direct non-null to non-null token jump`() =
        runTest {
            val memberADoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 5)
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val authRepository = FakeAuthRepository(currentUser = User(uid = "member-a"))
            val repository = buildRepository(tokenStore = tokenStore, authRepository = authRepository) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(memberADoc), HttpStatusCode.OK, jsonHeaders)
                    else -> error("unexpected ${request.method}")
                }
            }

            val emissions = mutableListOf<UserPreferences>()
            val job = launch {
                repository.observeUserPreferences().collect { emissions.add(it) }
            }
            advanceUntilIdle() // runs the collector to its first emission, and the baseline fetch to completion
            assertTrue(emissions.any { it.location == "ERCOT" }, "expected the baseline to land, got $emissions")

            // B signs in directly - no observed null in between, but a genuinely different token
            // string for a genuinely different account - with no getter call following.
            authRepository.currentUser = User(uid = "member-b")
            tokenStore.saveToken("member-b-token")
            advanceUntilIdle() // lets the repository's own tokenFlow collector react, with no getter call

            assertEquals(
                "CAISO_NORTH",
                emissions.last().location,
                "the already-subscribed collector must reset on a direct non-null token jump to a different account"
            )
            job.cancel()
        }

    // --- EMBIT-A20 ROUND 2 ITEM 1: the live-session check runs before EVERY putToServer ------------

    @Test
    fun `a cached-baseline flush queued behind another aborts on a switch`() =
        runTest(UnconfinedTestDispatcher()) {
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val authRepository = FakeAuthRepository(currentUser = User(uid = "member-a"))
            val syncStateStore = FakeSyncStateStore()
            var putCount = 0
            val puts = mutableListOf<AppSettingsWire>()
            val putGate = CompletableDeferred<Unit>()
            // Confirms job1's PUT request has actually reached the engine (and so already took its
            // own FlushAttempt snapshot, before job2 or the switch below) - MockEngine resolves
            // requests on its own internal dispatcher rather than inline, so this cannot be assumed
            // just from launch() ordering alone.
            val reachedSecondPut = CompletableDeferred<Unit>()
            val repository = buildRepository(
                tokenStore = tokenStore,
                syncStateStore = syncStateStore,
                authRepository = authRepository
            ) { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(AppSettingsWire(updatedAt = 1)), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> {
                        putCount++
                        // Only the edit under test (the 2nd PUT attempt) is held in flight - the
                        // warm-up PUT below must settle immediately so it can populate
                        // serverDocCache before job1/job2 ever run.
                        if (putCount > 1) {
                            reachedSecondPut.complete(Unit)
                            putGate.await()
                        }
                        val body = decodeBody(request)
                        puts.add(body)
                        respond(encode(body.copy(updatedAt = body.updatedAt + 1)), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }
            // The repository's own tokenFlow collector is bound to this test's own testScheduler
            // (see buildRepository) but, like the warm-up flush and job1/job2 below, never
            // actually runs until the scheduler is drained - this test deliberately never drains
            // it again once the switch below lands, so activeMemberKey never catches up to it,
            // exactly the stale bookkeeping stillCurrent's live memberKey() re-derivation must
            // guard against on its own.
            drain { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = true)) } // warms serverDocCache
            assertEquals(1, putCount, "the warm-up edit's own PUT")

            // Member A's second edit: a cached baseline is already warm, so its own flush PUTs
            // straight away - that PUT is held in flight by putGate.
            val job1 = launch { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) }
            advanceUntilIdle()
            reachedSecondPut.await()
            // job1 is now parked on putGate, inside doFlush, holding flushMutex - its own
            // FlushAttempt snapshot (dirty = [SYNC] only) was already taken before this point.

            // Member A's third edit queues behind job1's flushMutex hold. Its own flush will also
            // see a cached (non-null) baseline - job1's finishFlush rejects its own commit once it
            // notices this edit's generation bump raced ahead of it, so serverDocCache is left
            // exactly as the warm-up edit set it, never reset to null.
            val job2 = launch { repository.updateTheme("dark") }
            // Lets job2 run up to the point where it blocks on flushMutex (held by job1) - without
            // this, job2's launch is merely queued, and its edit wouldn't be recorded (under A)
            // until after the switch below, which would defeat the scenario this test targets.
            yield()

            // B signs in before job1's PUT resolves and before job2 ever gets to run doFlush.
            tokenStore.clear()
            authRepository.currentUser = User(uid = "member-b")
            tokenStore.saveToken("member-b-token")

            putGate.complete(Unit) // job1's PUT completes and commits, releasing flushMutex
            advanceUntilIdle()
            job1.join()
            job2.join()

            assertEquals(2, putCount, "the warm-up PUT, plus job1's; job2's queued flush must abort instead of PUTting")
            assertFalse(puts[1].sync.autoSyncEnabled, "job1's own edit - the only PUT after warm-up that should have gone out")
            assertEquals("system", puts[1].preferences.theme, "job2's theme edit must never reach the server under B's bearer")
        }

    // --- EMBIT-A20 ROUND 2 ITEM 2: a member switch updates bookkeeping even mid-fetch ---------------

    @Test
    fun `a member switch mid-fetch still discards that fetch's result`() =
        runTest {
            val memberADoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 5)
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val authRepository = FakeAuthRepository(currentUser = User(uid = "member-a"))
            val gate = CompletableDeferred<Unit>()
            val reachedGet = CompletableDeferred<Unit>()
            // buildRepository binds both the repository's own scope (the tokenFlow collector that
            // reacts to the sign-in below) and the MockEngine's own request dispatch to this
            // test's testScheduler, so every step below is driven forward only by
            // advanceUntilIdle() - never by a real dispatcher racing this test under CPU load
            // (card EMBIT-A21).
            val repository = buildRepository(
                tokenStore = tokenStore,
                authRepository = authRepository
            ) { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        reachedGet.complete(Unit)
                        gate.await() // delays member A's baseline GET
                        respond(encode(memberADoc), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }

            // Member A's first read kicks off the gated baseline fetch (in the repository's own
            // scope); draining the scheduler runs it up to the point where it parks on the gate,
            // inside the MockEngine's own request dispatch.
            val job = launch { repository.getUserPreferences() }
            advanceUntilIdle()
            reachedGet.await()

            // B signs in directly while A's baseline GET is still in flight - no observed null in
            // between, so this is reactToPossibleMemberSwitch's own path (not the sign-out one),
            // the one this item hardens against ever skipping the generation bump / activeMemberKey
            // update that applyInitialFetchedDoc relies on to discard A's in-flight fetch below.
            // Draining the scheduler again lets the repository's own tokenFlow collector (bound to
            // the same testScheduler) actually react to it, rather than this test assuming it ran
            // inline on a real dispatcher.
            authRepository.currentUser = User(uid = "member-b")
            tokenStore.saveToken("member-b-token")
            advanceUntilIdle()

            gate.complete(Unit) // A's delayed GET now lands, after the switch
            advanceUntilIdle()
            job.join()

            assertEquals(
                "CAISO_NORTH",
                repository.getUserPreferences().getOrNull()!!.location,
                "B's cache and visible view must hold B's own defaults, never A's fetched document"
            )
        }
}
