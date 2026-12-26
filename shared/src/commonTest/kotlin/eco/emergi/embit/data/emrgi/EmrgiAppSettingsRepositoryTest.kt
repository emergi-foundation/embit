package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.FakeSyncStateStore
import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EnergyProductType
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.UserPreferences
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmrgiAppSettingsRepositoryTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))
    private val wireJson = Json { ignoreUnknownKeys = true }

    private fun buildRepository(
        engine: HttpClientEngine,
        tokenStore: TokenStore = FakeTokenStore(initialToken = "token"),
        syncStateStore: FakeSyncStateStore = FakeSyncStateStore(),
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined
    ) = EmrgiAppSettingsRepository(
        apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = DefaultSignedOutSignal()
        ),
        syncStateStore = syncStateStore,
        tokenStore = tokenStore,
        dispatcher = dispatcher
    )

    private fun encode(doc: AppSettingsWire): String = wireJson.encodeToString(AppSettingsWire.serializer(), doc)

    private fun decodeBody(request: HttpRequestData): AppSettingsWire =
        wireJson.decodeFromString(
            AppSettingsWire.serializer(),
            (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        )

    // --- Round trips: one per document -----------------------------------------------------------

    @Test
    fun `sync settings round trip - GET then edit then PUT`() = runTest(UnconfinedTestDispatcher()) {
        // `serverState` tracks what a real server would hold, so that a background refresh
        // triggered by a *later* read (e.g. the final assertion below) can never look like a
        // stale overwrite - it always reflects the latest successful PUT, exactly like the
        // real backend would.
        var serverState = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = true), updatedAt = 10)
        val puts = mutableListOf<AppSettingsWire>()
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine)

        assertTrue(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
        repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false))

        assertEquals(1, puts.size)
        assertEquals(10L, puts[0].updatedAt)
        assertFalse(puts[0].sync.autoSyncEnabled)
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    @Test
    fun `user preferences round trip - GET then edit then PUT`() = runTest(UnconfinedTestDispatcher()) {
        var serverState = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 20)
        val puts = mutableListOf<AppSettingsWire>()
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine)

        assertEquals("ERCOT", repository.getUserPreferences().getOrNull()!!.location)
        repository.updateLocation("PJM")

        assertEquals(1, puts.size)
        assertEquals(20L, puts[0].updatedAt)
        assertEquals("PJM", puts[0].preferences.location)
        assertEquals("PJM", repository.getUserPreferences().getOrNull()!!.location)
    }

    @Test
    fun `participation settings round trip - GET then edit then PUT`() = runTest(UnconfinedTestDispatcher()) {
        var serverState = AppSettingsWire(vpp = ParticipationSettings(enabled = false), updatedAt = 30)
        val puts = mutableListOf<AppSettingsWire>()
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine)

        assertFalse(repository.getParticipationSettings().enabled)
        repository.updateParticipationSettings(ParticipationSettings(enabled = true))

        assertEquals(1, puts.size)
        assertEquals(30L, puts[0].updatedAt)
        assertTrue(puts[0].vpp.enabled)
        assertTrue(repository.getParticipationSettings().enabled)
    }

    @Test
    fun `analytics consent round trip - GET then edit then PUT`() = runTest(UnconfinedTestDispatcher()) {
        var serverState = AppSettingsWire(analyticsConsent = AnalyticsConsent(analyticsEnabled = false), updatedAt = 40)
        val puts = mutableListOf<AppSettingsWire>()
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine)

        // Cache-first: the live collector's first emission is the (empty-cache) default; the
        // background fetch's result follows as the second. MockEngine resolves the GET on its
        // own internal dispatcher rather than inline, so the second emission is awaited via a
        // signal instead of asserted synchronously right after launching the collector.
        val emissions = mutableListOf<AnalyticsConsent>()
        val secondEmission = CompletableDeferred<Unit>()
        val job = launch {
            repository.getAnalyticsConsent().collect {
                emissions.add(it)
                if (emissions.size == 2) secondEmission.complete(Unit)
            }
        }
        secondEmission.await()
        assertEquals(2, emissions.size)
        assertFalse(emissions.last().analyticsEnabled)

        repository.updateAnalyticsConsent(AnalyticsConsent(analyticsEnabled = true))

        assertEquals(1, puts.size)
        assertEquals(40L, puts[0].updatedAt)
        assertTrue(puts[0].analyticsConsent.analyticsEnabled)
        assertTrue(emissions.last().analyticsEnabled)
        job.cancel()
    }

    // --- 409 merge-and-retry-once ------------------------------------------------------------------

    @Test
    fun `a 409 refetches and merges before retrying once - no second 409`() = runTest(UnconfinedTestDispatcher()) {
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
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine)

        repository.getSyncSettings() // warms the cache with initialDoc (updatedAt = 1)
        repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false))

        assertEquals(2, putCount, "one conflicting PUT, one successful retry")
        assertEquals(2, getCount, "the initial warm-up GET, plus one refetch after the 409")
        assertEquals("PJM", repository.getUserPreferences().getOrNull()!!.location)
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    // --- Local-only mode: never touches the network -------------------------------------------------

    @Test
    fun `local-only mode never makes an http request`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine {
            requestCount++
            respond("", HttpStatusCode.OK)
        }
        val repository = buildRepository(engine, tokenStore = FakeTokenStore(initialToken = null))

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
    fun `a network error on GET serves the warm cache instead of throwing`() = runTest(UnconfinedTestDispatcher()) {
        var online = true
        val serverDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = false), updatedAt = 5)
        val engine = MockEngine {
            if (online) respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
            else throw IllegalStateException("connection refused")
        }
        val repository = buildRepository(engine)

        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled) // warms the cache

        online = false
        val stillCached = repository.getSyncSettings()

        assertTrue(stillCached.isSuccess)
        assertFalse(stillCached.getOrNull()!!.autoSyncEnabled)
    }

    // --- observeUserPreferences(): a live Flow ------------------------------------------------------

    @Test
    fun `observeUserPreferences emits again after a local save`() = runTest {
        var serverState = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 1)
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    serverState = decodeBody(request).copy(updatedAt = serverState.updatedAt + 1)
                    respond(encode(serverState), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = buildRepository(engine, dispatcher = StandardTestDispatcher(testScheduler))
        // Warms the cache (and visibleFlow) with the server's value *before* the collector below
        // starts, so its first emission can never race the warm-up fetch itself - it is guaranteed
        // to see "ERCOT" the instant it subscribes, exactly like a real cold `observeView()` start.
        repository.getUserPreferences()
        val emissions = mutableListOf<UserPreferences>()
        val job = launch { repository.observeUserPreferences().collect { emissions.add(it) } }
        advanceUntilIdle()

        repository.updateLocation("PJM")
        advanceUntilIdle()

        job.cancel()
        assertTrue(emissions.size >= 2, "expected at least the server value and the edited value, got $emissions")
        assertEquals("ERCOT", emissions.first().location)
        assertEquals("PJM", emissions.last().location)
    }

    // --- Offline-first writes: cached, dirty, retried on the next sync run --------------------------

    @Test
    fun `an offline write is cached as dirty and flushed exactly once on recovery`() = runTest(UnconfinedTestDispatcher()) {
        var online = false
        var putCount = 0
        var serverState = AppSettingsWire(updatedAt = 10)
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine)
        repository.getSyncSettings() // warms the cache so the later flush needs no baseline fetch

        repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) // PUT attempted, fails (offline)
        assertEquals(0, putCount)

        online = true
        repository.retryPendingWrites()

        assertEquals(1, putCount, "exactly one PUT once the network recovers")
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    @Test
    fun `local-only edits merge into the fetched server document on sign-in`() = runTest(UnconfinedTestDispatcher()) {
        // Distinct from every default so the assertions below can tell "server's real value"
        // apart from "an all-defaults document".
        val serverDoc = AppSettingsWire(
            sync = SyncSettings(syncOnWifiOnly = false),
            preferences = UserPreferencesWire(location = "ERCOT"),
            updatedAt = 42
        )
        var putCount = 0
        val tokenStore = FakeTokenStore(initialToken = null)
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine, tokenStore = tokenStore)

        // A local-only edit, made before ever signing in: no network at all.
        repository.updateParticipationSettings(ParticipationSettings(enabled = true))

        tokenStore.saveToken("token") // sign in
        repository.retryPendingWrites()

        assertEquals(1, putCount)
    }

    // --- Dirty edits are tracked per field, not as whole section snapshots --------------------------

    @Test
    fun `a local-only theme edit merges with the server's other preference fields on sign-in`() =
        runTest(UnconfinedTestDispatcher()) {
            var serverState = AppSettingsWire(
                preferences = UserPreferencesWire(location = "CAISO", notificationsEnabled = false),
                updatedAt = 7
            )
            var putCount = 0
            val tokenStore = FakeTokenStore(initialToken = null)
            val engine = MockEngine { request ->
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
            val repository = buildRepository(engine, tokenStore = tokenStore)

            // Fresh install, before ever signing in: a local-only edit touches only `theme`.
            repository.updateTheme("dark")

            tokenStore.saveToken("token") // sign in: baseline fetch reveals the server's real document
            repository.retryPendingWrites()

            assertEquals(1, putCount)
            assertEquals("CAISO", repository.getUserPreferences().getOrNull()!!.location)
            assertEquals("dark", repository.getUserPreferences().getOrNull()!!.theme)
        }

    @Test
    fun `a 409 within the same section merges per field, keeping both devices changes`() =
        runTest(UnconfinedTestDispatcher()) {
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
            val engine = MockEngine { request ->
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
            val repository = buildRepository(engine)

            repository.getUserPreferences() // warms the cache with initialDoc (updatedAt = 1)
            repository.updateTheme("dark")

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
        runTest(UnconfinedTestDispatcher()) {
            // "system" is UserPreferencesWire's own default for `theme` - chosen deliberately so a
            // diff-against-baseline implementation would (wrongly) see "no change" and drop the edit.
            val serverDoc = AppSettingsWire(preferences = UserPreferencesWire(theme = "dark", location = "PJM"), updatedAt = 5)
            val tokenStore = FakeTokenStore(initialToken = null)
            val engine = MockEngine { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    HttpMethod.Put -> respond(encode(decodeBody(request).copy(updatedAt = 6)), HttpStatusCode.OK, jsonHeaders)
                    else -> error("unexpected ${request.method}")
                }
            }
            val repository = buildRepository(engine, tokenStore = tokenStore)

            // Local-only edit, before ever signing in: explicitly sets `theme` to its own default.
            repository.updateTheme("system")
            assertEquals("system", repository.getUserPreferences().getOrNull()!!.theme)

            tokenStore.saveToken("token") // sign in: reveals the server's real document (theme = dark)
            repository.retryPendingWrites()

            val afterSignIn = repository.getUserPreferences().getOrNull()!!
            assertEquals("system", afterSignIn.theme, "the explicit local edit survives even though it equals the default")
            assertEquals("PJM", afterSignIn.location, "the server's untouched field still applies")
        }

    @Test
    fun `updateTheme never marks the untouched location field as locally edited`() =
        runTest(UnconfinedTestDispatcher()) {
            val initialDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "CAISO", theme = "system"), updatedAt = 1)
            // The other device changes `location` - a sibling field in the same `preferences`
            // section - while this device's own PUT (for `theme` only) is in flight.
            val serverAfterOtherDeviceEdit = initialDoc.copy(
                preferences = initialDoc.preferences.copy(location = "ERCOT"),
                updatedAt = 2
            )
            var serverState = initialDoc
            var putCount = 0
            val engine = MockEngine { request ->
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
            val repository = buildRepository(engine)

            repository.getUserPreferences() // warms the cache with initialDoc
            repository.updateTheme("dark") // touches only `theme`

            assertEquals(2, putCount, "one conflicting PUT, one successful retry - no second 409")
            val after = repository.getUserPreferences().getOrNull()!!
            // If updateTheme had wrongly marked `location` dirty too, the merge after the refetch
            // would have kept this device's stale "CAISO" instead of the other device's "ERCOT".
            assertEquals("ERCOT", after.location, "never locally dirtied, so the other device's change applies")
            assertEquals("dark", after.theme)
        }

    // --- Race: a slow background refresh must not clobber a newer local edit ------------------------

    @Test
    fun `a slow background refresh never clobbers a newer local edit`() = runTest(UnconfinedTestDispatcher()) {
        val initialDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = true), updatedAt = 1)
        val staleRefetch = initialDoc.copy(sync = SyncSettings(autoSyncEnabled = false), updatedAt = 2)
        val gate = CompletableDeferred<Unit>()
        // Signals that the background refresh's GET has actually reached the engine, so the test
        // never has to guess how long that (fire-and-forget) coroutine takes to get scheduled.
        val reachedSecondGet = CompletableDeferred<Unit>()
        var getCount = 0
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine, dispatcher = Dispatchers.Unconfined)

        repository.getParticipationSettings() // GET #1: warms the cache
        repository.getParticipationSettings() // GET #2: kicks off a background refresh
        reachedSecondGet.await()
        assertEquals(2, getCount)

        // A newer local edit races ahead of that slow refresh; the PUT it triggers fails
        // (offline), so the edit stays dirty.
        repository.updateParticipationSettings(ParticipationSettings(enabled = true))

        gate.complete(Unit) // let the stale GET #2 resolve now

        assertTrue(repository.getParticipationSettings().enabled, "the newer edit must survive")
        assertTrue(
            repository.getSyncSettings().getOrNull()!!.autoSyncEnabled,
            "the stale refetch's sync value must never have overwritten the cache"
        )
    }

    @Test
    fun `an edit during the initial GET is merged over the fetched baseline, not discarded`() =
        runTest(UnconfinedTestDispatcher()) {
            // Differs from the default (true) so a result of "false" can only have come from this
            // response - never from an empty/defaulted cache.
            val serverDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = false, maxBatchSize = 250), updatedAt = 5)
            val gate = CompletableDeferred<Unit>()
            var getCount = 0
            val engine = MockEngine { request ->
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
            val repository = buildRepository(engine, dispatcher = Dispatchers.Unconfined)

            val job = launch { repository.getSyncSettings() } // parks on the gated initial GET

            // Races ahead of that in-flight fetch; its own flush attempt fails (offline), so the
            // edit stays dirty rather than being committed.
            repository.saveSyncSettings(SyncSettings(maxBatchSize = 5))

            gate.complete(Unit) // the initial GET resolves after the edit
            job.join()

            val result = repository.getSyncSettings().getOrNull()!!
            assertFalse(result.autoSyncEnabled, "the fetched baseline must be kept, not discarded")
            assertEquals(5, result.maxBatchSize, "the dirty edit made during the fetch must still be merged on top")
        }

    // --- Flush atomicity ------------------------------------------------------------------------

    @Test
    fun `overlapping flush attempts never both PUT - the second finds nothing left dirty`() = runTest(UnconfinedTestDispatcher()) {
        var serverState = AppSettingsWire(updatedAt = 1)
        var putCount = 0
        val putGate = CompletableDeferred<Unit>()
        val engine = MockEngine { request ->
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
        val repository = buildRepository(engine)
        repository.getSyncSettings() // warms the cache

        val job1 = launch { repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) }
        // job1's PUT is now parked on putGate; a second, overlapping flush attempt must not race it.
        val job2 = launch { repository.retryPendingWrites() }

        putGate.complete(Unit)
        job1.join()
        job2.join()

        assertEquals(1, putCount, "the second overlapping flush must wait, then find nothing left dirty")
        assertFalse(repository.getSyncSettings().getOrNull()!!.autoSyncEnabled)
    }

    @Test
    fun `a committed flush bumps the generation so a late GET is discarded`() =
        runTest(UnconfinedTestDispatcher()) {
            val initialDoc = AppSettingsWire(sync = SyncSettings(autoSyncEnabled = true), updatedAt = 1)
            var online = false
            var serverState = initialDoc
            val gate = CompletableDeferred<Unit>()
            val reachedSecondGet = CompletableDeferred<Unit>()
            var getCount = 0
            val engine = MockEngine { request ->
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
            val repository = buildRepository(engine, dispatcher = Dispatchers.Unconfined)

            repository.getSyncSettings() // GET #1: warms the cache
            repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false)) // offline: PUT fails, stays dirty

            repository.getSyncSettings() // GET #2: captures the dirty edit's generation, then is delayed
            reachedSecondGet.await()

            online = true
            repository.retryPendingWrites() // the dirty edit's PUT now succeeds and commits

            gate.complete(Unit) // the stale GET #2 - captured before this commit - lands late

            assertFalse(
                repository.getSyncSettings().getOrNull()!!.autoSyncEnabled,
                "the committed flush must survive a GET that started before it but resolves after it"
            )
        }

    // --- Cache-first reads: even an empty cache emits before the network replies ------------------

    @Test
    fun `observeUserPreferences emits defaults immediately, then the delayed fetch`() =
        runTest(UnconfinedTestDispatcher()) {
            val serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 9)
            val gate = CompletableDeferred<Unit>()
            val engine = MockEngine { request ->
                when (request.method) {
                    HttpMethod.Get -> {
                        gate.await() // delay the response so the first emission can be observed before it
                        respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method}")
                }
            }
            val repository = buildRepository(engine, dispatcher = Dispatchers.Unconfined)

            val emissions = mutableListOf<UserPreferences>()
            // MockEngine resolves the GET on its own internal dispatcher rather than inline, so
            // the second emission (after the gate opens) is awaited via a signal instead of
            // asserted synchronously right after completing the gate.
            val secondEmission = CompletableDeferred<Unit>()
            val job = launch {
                repository.observeUserPreferences().collect {
                    emissions.add(it)
                    if (emissions.size == 2) secondEmission.complete(Unit)
                }
            }

            assertEquals(1, emissions.size, "the first emission must land before the network reply")
            assertEquals("CAISO_NORTH", emissions.first().location, "defaults, since the cache is empty and the fetch hasn't resolved yet")

            gate.complete(Unit)
            secondEmission.await()

            assertEquals(2, emissions.size)
            assertEquals("ERCOT", emissions.last().location)
            job.cancel()
        }

    @Test
    fun `an empty cache's first emission still includes a dirty local edit`() = runTest(UnconfinedTestDispatcher()) {
        val serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 9)
        val gate = CompletableDeferred<Unit>()
        val tokenStore = FakeTokenStore(initialToken = null) // local-only, for the dirty edit below
        val syncStateStore = FakeSyncStateStore()
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> {
                    gate.await()
                    respond(encode(serverDoc), HttpStatusCode.OK, jsonHeaders)
                }
                HttpMethod.Put -> respond(encode(decodeBody(request).copy(updatedAt = 10)), HttpStatusCode.OK, jsonHeaders)
                else -> error("unexpected ${request.method}")
            }
        }
        val warmUp = buildRepository(engine, tokenStore = tokenStore, syncStateStore = syncStateStore, dispatcher = Dispatchers.Unconfined)
        warmUp.updateTheme("dark") // local-only edit, cached as dirty - no network at all

        tokenStore.saveToken("token") // sign in
        // A fresh repository instance, as a real cold app-restart would create, reading the same cache.
        val repository = buildRepository(engine, tokenStore = tokenStore, syncStateStore = syncStateStore, dispatcher = Dispatchers.Unconfined)

        val emissions = mutableListOf<UserPreferences>()
        // MockEngine resolves the GET on its own internal dispatcher rather than inline, so the
        // second emission (after the gate opens) is awaited via a signal instead of asserted
        // synchronously right after completing the gate.
        val secondEmission = CompletableDeferred<Unit>()
        val job = launch {
            repository.observeUserPreferences().collect {
                emissions.add(it)
                if (emissions.size == 2) secondEmission.complete(Unit)
            }
        }

        assertEquals(1, emissions.size)
        assertEquals("dark", emissions.first().theme, "the dirty local edit applies even before the baseline fetch resolves")
        assertEquals("CAISO_NORTH", emissions.first().location, "still the default - the baseline hasn't been fetched yet")

        gate.complete(Unit)
        secondEmission.await()

        assertEquals(2, emissions.size)
        assertEquals("ERCOT", emissions.last().location)
        assertEquals("dark", emissions.last().theme, "the local edit still wins over the server's fetched value")
        job.cancel()
    }

    // --- Cache is scoped per member: signing out must never leak into the next sign-in -----------

    @Test
    fun `member B's first read and first PUT never carry member A's cached data`() =
        runTest(UnconfinedTestDispatcher()) {
            var serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 5)
            val puts = mutableListOf<AppSettingsWire>()
            val engine = MockEngine { request ->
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
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val syncStateStore = FakeSyncStateStore()
            val repository = buildRepository(engine, tokenStore = tokenStore, syncStateStore = syncStateStore)

            // Member A reads and caches their own settings.
            assertEquals("ERCOT", repository.getUserPreferences().getOrNull()!!.location)

            // Member A signs out; member B signs in on the same device - the server now answers
            // with B's own document (a different location, a lower updated_at).
            tokenStore.clear()
            serverDoc = AppSettingsWire(preferences = UserPreferencesWire(location = "PJM"), updatedAt = 1)
            tokenStore.saveToken("member-b-token")

            // B's own read must reflect B's document, never A's cached "ERCOT".
            assertEquals("PJM", repository.getUserPreferences().getOrNull()!!.location)

            repository.updateLocation("CAISO")

            assertEquals(1, puts.size)
            assertEquals(1L, puts[0].updatedAt, "B's own baseline, never A's")
            assertEquals("CAISO", puts[0].preferences.location, "B's own edit, never any trace of A's data")
        }

    @Test
    fun `a 401 clears the signed-out member's cache the same way an explicit sign-out does`() =
        runTest(UnconfinedTestDispatcher()) {
            val memberADoc = AppSettingsWire(preferences = UserPreferencesWire(location = "ERCOT"), updatedAt = 5)
            val tokenStore = FakeTokenStore(initialToken = "member-a-token")
            val syncStateStore = FakeSyncStateStore()
            val engine = MockEngine { request ->
                when (request.method) {
                    HttpMethod.Get -> respond(encode(memberADoc), HttpStatusCode.OK, jsonHeaders)
                    else -> error("unexpected ${request.method}")
                }
            }
            val repository = buildRepository(engine, tokenStore = tokenStore, syncStateStore = syncStateStore)
            assertEquals("ERCOT", repository.getUserPreferences().getOrNull()!!.location)

            // A 401 elsewhere in the app clears the bearer exactly like an explicit sign-out.
            tokenStore.clear()

            assertEquals(
                "CAISO_NORTH",
                repository.getUserPreferences().getOrNull()!!.location,
                "the signed-out member's cache must not survive as the local-only view"
            )
        }
}
