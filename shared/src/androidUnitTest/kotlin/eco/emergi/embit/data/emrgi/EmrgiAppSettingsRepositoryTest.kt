package eco.emergi.embit.data.emrgi

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eco.emergi.embit.data.local.EmbitDatabase
import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EventPriority
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncInterval
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import eco.emergi.embit.platform.TokenStore
import eco.emergi.embit.test.fakes.FakeAuthRepository
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Exercises [EmrgiAppSettingsRepository] against `GET/PUT /api/v1/me/app-settings` (EMBIT-B6)
 * via [MockEngine] — never a live server. Lives in androidUnitTest (not commonTest) because it
 * needs a real [EmbitDatabase] backed by [JdbcSqliteDriver] for the offline `SyncState` cache.
 */
class EmrgiAppSettingsRepositoryTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    private fun freshDatabase(): EmbitDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        EmbitDatabase.Schema.create(driver)
        return EmbitDatabase(driver)
    }

    private fun repository(
        engine: HttpClientEngine,
        tokenStore: TokenStore = FakeTokenStore(initialToken = "a-bearer-token"),
        database: EmbitDatabase = freshDatabase(),
        userId: String = "member-1",
        backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob())
    ) = EmrgiAppSettingsRepository(
        apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = DefaultSignedOutSignal()
        ),
        tokenStore = tokenStore,
        database = database,
        authRepository = FakeAuthRepository(currentUser = User(uid = userId)),
        backgroundScope = backgroundScope
    )

    private fun bodyOf(request: io.ktor.client.request.HttpRequestData): String =
        (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private suspend fun awaitUntil(maxYields: Int = 10_000, condition: () -> Boolean) {
        var remaining = maxYields
        while (!condition() && remaining > 0) {
            yield()
            remaining--
        }
    }

    private fun documentJson(theme: String = "system", updatedAt: Long = 100L, autoSync: Boolean = true) = """
        {
          "sync": {"autoSyncEnabled": $autoSync, "syncOnWifiOnly": true, "syncInterval": "HOURLY", "maxBatchSize": 100},
          "preferences": {"location": "CAISO_NORTH", "energyProductType": "STANDARD_GRID", "notificationsEnabled": true, "optimalChargingEnabled": true, "theme": "$theme", "highContrastMode": false},
          "vpp": {"enabled": false, "minimumPriority": "MEDIUM", "allowBatterySaver": true, "allowBackgroundSync": true, "allowNetworkControl": true, "maxDurationMinutes": 120},
          "analytics_consent": {"analyticsEnabled": true, "crashlyticsEnabled": true, "anonymousDataSharingEnabled": false, "personalizedRecommendationsEnabled": true, "consentTimestamp": 0, "consentVersion": "1.0"},
          "updated_at": $updatedAt
        }
    """.trimIndent()

    @Test
    fun `round-trip GET edit PUT sends last-seen updated_at`() = runBlocking {
        var putBody: String? = null
        var putCount = 0
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(documentJson(theme = "system", updatedAt = 100L), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    putCount++
                    putBody = bodyOf(request)
                    respond(documentJson(theme = "dark", updatedAt = 101L), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = repository(engine)

        val fetched = repository.getUserPreferences().getOrThrow()
        assertEquals("system", fetched.theme)

        val saveResult = repository.updateTheme("dark")

        assertTrue(saveResult.isSuccess)
        assertEquals(1, putCount)
        assertTrue(putBody!!.contains("\"updated_at\":100"), "PUT must send the last-seen updated_at: $putBody")
        assertTrue(putBody!!.contains("\"theme\":\"dark\""))

        val reread = repository.getUserPreferences()
        // A cached read always succeeds immediately; the cache is refreshed in the background.
        assertTrue(reread.isSuccess)
    }

    @Test
    fun `write with no prior read fetches server first`() = runBlocking {
        var getCount = 0
        var putBody: String? = null
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> {
                    getCount++
                    respond(documentJson(theme = "system", updatedAt = 777L), HttpStatusCode.OK, jsonHeaders)
                }
                HttpMethod.Put -> {
                    putBody = bodyOf(request)
                    respond(documentJson(theme = "dark", updatedAt = 778L), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = repository(engine)

        val result = repository.updateTheme("dark")

        assertTrue(result.isSuccess)
        assertEquals(1, getCount, "the very first write must fetch the server document before PUTting")
        assertTrue(putBody!!.contains("\"updated_at\":777"), putBody)
        assertFalse(putBody!!.contains("\"updated_at\":0"), "must never send the all-defaults updated_at=0: $putBody")
    }

    @Test
    fun `409 on PUT refetches, merges, and retries once`() = runBlocking {
        var putCount = 0
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(
                    documentJson(theme = "system", updatedAt = 200L, autoSync = false),
                    HttpStatusCode.OK,
                    jsonHeaders
                )
                HttpMethod.Put -> {
                    putCount++
                    if (putCount == 1) {
                        respond("conflict", HttpStatusCode.Conflict)
                    } else {
                        val body = bodyOf(request)
                        // The retried PUT must carry the server's untouched "sync" section
                        // (autoSyncEnabled=false) and this call's own edited theme.
                        assertTrue(body.contains("\"autoSyncEnabled\":false"), body)
                        assertTrue(body.contains("\"theme\":\"dark\""), body)
                        respond(documentJson(theme = "dark", updatedAt = 201L, autoSync = false), HttpStatusCode.OK, jsonHeaders)
                    }
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val database = freshDatabase()
        // Seed a stale cache (updated_at=100, autoSync=true) so the first PUT attempt is based on it.
        val seedRepo = repository(MockEngine { respond(documentJson(updatedAt = 100L), HttpStatusCode.OK, jsonHeaders) }, database = database)
        seedRepo.getUserPreferences()

        val repository = repository(engine, database = database)

        val result = repository.updateTheme("dark")

        assertTrue(result.isSuccess)
        assertEquals(2, putCount, "expected exactly one retry after the 409")

        val cachedJson = database.syncStateQueries.getSyncState("app_settings_cache").executeAsOneOrNull()?.value_
        assertTrue(cachedJson != null && cachedJson.contains("\"theme\":\"dark\""), cachedJson)
        assertTrue(cachedJson!!.contains("\"autoSyncEnabled\":false"), "server's untouched sync section must win: $cachedJson")
    }

    @Test
    fun `offline read serves cached values`() = runBlocking {
        val database = freshDatabase()
        val seedEngine = MockEngine { respond(documentJson(theme = "dark", updatedAt = 50L), HttpStatusCode.OK, jsonHeaders) }
        repository(seedEngine, database = database).getUserPreferences()

        val offlineEngine = MockEngine { throw java.io.IOException("offline") }
        val repository = repository(offlineEngine, database = database)

        val result = repository.getUserPreferences()

        assertTrue(result.isSuccess)
        assertEquals("dark", result.getOrThrow().theme)
    }

    @Test
    fun `reads serve cache immediately, refresh in background`() = runBlocking {
        val database = freshDatabase()
        val seedEngine = MockEngine { respond(documentJson(theme = "system", updatedAt = 50L), HttpStatusCode.OK, jsonHeaders) }
        repository(seedEngine, database = database).getUserPreferences()

        var getCount = 0
        val refreshEngine = MockEngine { request ->
            getCount++
            respond(documentJson(theme = "dark", updatedAt = 60L), HttpStatusCode.OK, jsonHeaders)
        }
        val backgroundScope = CoroutineScope(SupervisorJob())
        val repository = repository(refreshEngine, database = database, backgroundScope = backgroundScope)

        val immediate = repository.getUserPreferences().getOrThrow()
        assertEquals("system", immediate.theme, "a cached read must not wait on the network")

        backgroundScope.coroutineContext[Job]!!.children.toList().joinAll()
        assertEquals(1, getCount, "the background refresh must hit the network exactly once")

        val afterRefresh = repository.getUserPreferences().getOrThrow()
        assertEquals("dark", afterRefresh.theme, "the background refresh must update the cache for the next read")
    }

    @Test
    fun `offline write caches dirty, retryPendingWrites flushes one PUT`() = runBlocking {
        val database = freshDatabase()
        val seedEngine = MockEngine { respond(documentJson(theme = "system", updatedAt = 50L), HttpStatusCode.OK, jsonHeaders) }
        repository(seedEngine, database = database).getUserPreferences()

        val offlineEngine = MockEngine { throw java.io.IOException("offline") }
        val offlineRepository = repository(offlineEngine, database = database)

        val writeResult = offlineRepository.updateTheme("dark")

        assertTrue(writeResult.isSuccess, "a write while offline must be cached locally, not fail")
        val cachedAfterOffline = database.syncStateQueries.getSyncState("app_settings_cache").executeAsOneOrNull()?.value_
        assertTrue(cachedAfterOffline != null && cachedAfterOffline.contains("\"theme\":\"dark\""), cachedAfterOffline)
        val dirtyFlag = database.syncStateQueries.getSyncState("app_settings_dirty").executeAsOneOrNull()?.value_
        assertEquals("true", dirtyFlag, "the failed write must be flagged dirty")

        var putCount = 0
        var putBody: String? = null
        val onlineEngine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Put -> {
                    putCount++
                    putBody = bodyOf(request)
                    respond(documentJson(theme = "dark", updatedAt = 51L), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val onlineRepository = repository(onlineEngine, database = database)

        val flushed = onlineRepository.retryPendingWrites()

        assertTrue(flushed.isSuccess)
        assertEquals(1, putCount, "recovering from offline must flush exactly one PUT carrying the merged document")
        assertTrue(putBody!!.contains("\"theme\":\"dark\""), putBody)
        assertTrue(putBody!!.contains("\"updated_at\":50"), putBody)
        val dirtyFlagAfterFlush = database.syncStateQueries.getSyncState("app_settings_dirty").executeAsOneOrNull()?.value_
        assertEquals("false", dirtyFlagAfterFlush, "the dirty flag must be cleared once the flush succeeds")
    }

    @Test
    fun `local-only mode never makes an HTTP request`() = runBlocking {
        var requestCount = 0
        val engine = MockEngine { request ->
            requestCount++
            respond(documentJson(), HttpStatusCode.OK, jsonHeaders)
        }
        val tokenStore = FakeTokenStore(initialToken = null)
        val repository = repository(engine, tokenStore = tokenStore)

        val read = repository.getUserPreferences()
        val write = repository.updateTheme("dark")
        val rereadAfterWrite = repository.getUserPreferences()

        assertTrue(read.isSuccess)
        assertTrue(write.isSuccess)
        assertEquals("dark", rereadAfterWrite.getOrThrow().theme)
        assertEquals(0, requestCount, "local-only mode must never call the network for settings")
    }

    @Test
    fun `observeUserPreferences emits again after a PUT`() = runBlocking {
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(documentJson(theme = "system", updatedAt = 100L), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> respond(documentJson(theme = "dark", updatedAt = 101L), HttpStatusCode.OK, jsonHeaders)
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = repository(engine)
        repository.getUserPreferences() // seed the cache with "system"

        val emissions = mutableListOf<String>()
        val collectJob = launch { repository.observeUserPreferences().collect { emissions.add(it.theme) } }
        awaitUntil { emissions.isNotEmpty() }

        repository.updateTheme("dark")
        awaitUntil { emissions.size >= 2 }
        collectJob.cancel()

        assertEquals(listOf("system", "dark"), emissions)
    }

    @Test
    fun `sync settings round-trip`() = runBlocking {
        var putBody: String? = null
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(documentJson(updatedAt = 100L, autoSync = true), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    putBody = bodyOf(request)
                    respond(documentJson(updatedAt = 101L, autoSync = false), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = repository(engine)

        val before = repository.getSyncSettings().getOrThrow()
        assertTrue(before.autoSyncEnabled)

        val saved = repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false, syncInterval = SyncInterval.DAILY))

        assertTrue(saved.isSuccess)
        assertTrue(putBody!!.contains("\"updated_at\":100"), putBody)
        assertTrue(putBody!!.contains("\"autoSyncEnabled\":false"), putBody)
    }

    @Test
    fun `participation settings round-trip`() = runBlocking {
        var putBody: String? = null
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(documentJson(updatedAt = 100L), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    putBody = bodyOf(request)
                    respond(documentJson(updatedAt = 101L), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = repository(engine)

        val before = repository.getParticipationSettings().getOrThrow()
        assertFalse(before.enabled)

        val saved = repository.saveParticipationSettings(
            ParticipationSettings(enabled = true, minimumPriority = EventPriority.HIGH)
        )

        assertTrue(saved.isSuccess)
        assertTrue(putBody!!.contains("\"updated_at\":100"), putBody)
        assertTrue(putBody!!.contains("\"enabled\":true"), putBody)
    }

    @Test
    fun `analytics consent round-trip`() = runBlocking {
        var putBody: String? = null
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(documentJson(updatedAt = 100L), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    putBody = bodyOf(request)
                    respond(documentJson(updatedAt = 101L), HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = repository(engine)

        val before = repository.getAnalyticsConsent().getOrThrow()
        assertTrue(before.analyticsEnabled)

        val saved = repository.saveAnalyticsConsent(AnalyticsConsent(analyticsEnabled = false))

        assertTrue(saved.isSuccess)
        assertTrue(putBody!!.contains("\"updated_at\":100"), putBody)
        assertTrue(putBody!!.contains("\"analyticsEnabled\":false"), putBody)
    }
}
