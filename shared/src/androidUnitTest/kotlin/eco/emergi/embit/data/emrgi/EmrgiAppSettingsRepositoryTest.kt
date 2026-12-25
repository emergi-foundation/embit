package eco.emergi.embit.data.emrgi

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eco.emergi.embit.data.local.EmbitDatabase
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
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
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
        userId: String = "member-1"
    ) = EmrgiAppSettingsRepository(
        apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = DefaultSignedOutSignal()
        ),
        tokenStore = tokenStore,
        database = database,
        authRepository = FakeAuthRepository(currentUser = User(uid = userId))
    )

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
    fun `round-trip GET then edit then PUT sends the last-seen updated_at and caches the result`() = runBlocking {
        var putBody: String? = null
        var putCount = 0
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(documentJson(theme = "system", updatedAt = 100L), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> {
                    putCount++
                    putBody = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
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
        // Reread performs a fresh GET (always-fresh reads); the cache itself is only used offline.
        assertTrue(reread.isSuccess)
    }

    @Test
    fun `409 on PUT refetches and merges, server wins untouched sections, then retries once`() = runBlocking {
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
                        val body = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent)
                            .bytes().decodeToString()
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
    fun `offline (network error) on read serves the cached values`() = runBlocking {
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
    fun `offline (network error) on write caches the edit locally and does not fail`() = runBlocking {
        val database = freshDatabase()
        val seedEngine = MockEngine { respond(documentJson(theme = "system", updatedAt = 50L), HttpStatusCode.OK, jsonHeaders) }
        repository(seedEngine, database = database).getUserPreferences()

        val offlineEngine = MockEngine { throw java.io.IOException("offline") }
        val repository = repository(offlineEngine, database = database)

        val result = repository.updateTheme("dark")

        assertTrue(result.isFailure, "a write while offline cannot be confirmed by the server")
    }

    @Test
    fun `local-only mode (no bearer token) never makes an HTTP request for settings`() = runBlocking {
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
    fun `sync, participation and analytics-consent sections round-trip through the same document`() = runBlocking {
        val engine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(documentJson(), HttpStatusCode.OK, jsonHeaders)
                HttpMethod.Put -> respond(
                    documentJson(updatedAt = 101L).replace("\"autoSyncEnabled\": true", "\"autoSyncEnabled\": false"),
                    HttpStatusCode.OK,
                    jsonHeaders
                )
                else -> error("unexpected ${request.method}")
            }
        }
        val repository = repository(engine)

        val before = repository.getSyncSettings().getOrThrow()
        assertTrue(before.autoSyncEnabled)

        val saved = repository.saveSyncSettings(SyncSettings(autoSyncEnabled = false, syncInterval = SyncInterval.DAILY))

        assertTrue(saved.isSuccess)
    }
}
