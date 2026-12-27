package eco.emergi.embit.android.services

import android.content.Context
import eco.emergi.embit.data.emrgi.BearerValidationGate
import eco.emergi.embit.data.emrgi.EmrgiApiClient
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.SyncInterval
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.domain.usecases.sync.ImportBatteryDataUseCase
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.TokenStore
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for AppStateManager
 *
 * Verifies:
 * - Automatic sync is triggered once an emrgi bearer is stored (i.e. a successful
 *   `/auth/firebase/exchange`), never merely on Firebase authentication
 * - Sync only runs once per app session
 * - Sync uses correct parameters
 * - Success and failure cases are handled properly
 * - The first sync of a process is gated on a successful `GET /api/v1/me`, so a
 *   revoked/expired bearer loaded from disk never triggers a readings upload (EMBIT-A18)
 * - A 401 on that validation clears the bearer and signs out of Firebase through the one
 *   application-scoped `SignedOutSignal` handler, with no ViewModel involved at all (EMBIT-A18)
 *
 * Runs under [runBlocking] with a real dispatcher (not a virtual-time test dispatcher):
 * [EmrgiSessionRepository.restoreSession] now makes a real `MockEngine` HTTP round trip on
 * every sign-in, which (per `EmrgiApiClientConcurrencyTest`) hops onto a real background
 * dispatcher rather than being virtual-time-controlled, so a `StandardTestDispatcher`'s
 * `advanceUntilIdle()` cannot reliably drain it; `coVerify(timeout = ...)` polls in real time
 * instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppStateManagerTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    private lateinit var context: Context
    private lateinit var tokenFlow: MutableStateFlow<String?>
    private lateinit var tokenStore: TokenStore
    private lateinit var bidirectionalSyncUseCase: BidirectionalSyncUseCase
    private lateinit var getSyncSettingsUseCase: GetSyncSettingsUseCase
    private lateinit var appSettingsRepository: IAppSettingsRepository
    private lateinit var authRepository: IAuthRepository
    private lateinit var signedOutSignal: SignedOutSignal
    private lateinit var appStateManager: AppStateManager
    private val scheduledDataSyncContexts = mutableListOf<Context>()
    private val scheduledDataSyncSettings = mutableListOf<SyncSettings>()

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        tokenFlow = MutableStateFlow(null)
        tokenStore = mockk {
            every { tokenFlow } returns this@AppStateManagerTest.tokenFlow
            coEvery { getToken() } answers { this@AppStateManagerTest.tokenFlow.value }
            coEvery { saveToken(any()) } answers { this@AppStateManagerTest.tokenFlow.value = firstArg<String>() }
            coEvery { clear() } answers { this@AppStateManagerTest.tokenFlow.value = null }
        }
        bidirectionalSyncUseCase = mockk()
        getSyncSettingsUseCase = mockk()
        appSettingsRepository = mockk()
        authRepository = mockk {
            coEvery { signOut() } returns Result.success(Unit)
        }
        signedOutSignal = DefaultSignedOutSignal()
        scheduledDataSyncContexts.clear()
        scheduledDataSyncSettings.clear()
        coEvery { getSyncSettingsUseCase() } returns Result.success(SyncSettings())
        // Mirrors the one-shot stub above by default, so a test that doesn't care about the
        // observe()-driven reschedule (round 10 item 3) never sees an extra scheduleDataSync call.
        every { getSyncSettingsUseCase.observe() } returns flowOf(SyncSettings())
        coEvery { appSettingsRepository.retryPendingWrites() } returns Result.success(Unit)

        appStateManager = buildAppStateManager(defaultMeEngine())
    }

    @After
    fun teardown() {
        clearAllMocks()
    }

    /** Always accepts the bearer, so tests that don't care about the validation step itself can ignore it. */
    private fun defaultMeEngine(): HttpClientEngine = MockEngine {
        respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
    }

    /** Never emits, so tests that don't care about the connectivity-triggered retry can ignore it. */
    private fun noNetworkAvailability(): NetworkAvailability = object : NetworkAvailability {
        override val events: Flow<Unit> = MutableSharedFlow()
    }

    private fun buildAppStateManager(
        engine: HttpClientEngine,
        networkAvailability: NetworkAvailability = noNetworkAvailability(),
        validationRetryDelaysMs: List<Long> = listOf(30_000L, 120_000L, 600_000L)
    ): AppStateManager {
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = signedOutSignal
        )
        return AppStateManager(
            context = context,
            tokenStore = tokenStore,
            bidirectionalSyncUseCase = bidirectionalSyncUseCase,
            getSyncSettingsUseCase = getSyncSettingsUseCase,
            appSettingsRepository = appSettingsRepository,
            sessionRepository = EmrgiSessionRepository(apiClient, tokenStore),
            authRepository = authRepository,
            signedOutSignal = signedOutSignal,
            bearerValidationGate = BearerValidationGate(),
            dispatcher = Dispatchers.Default,
            scheduleDataSync = { ctx, settings ->
                scheduledDataSyncContexts.add(ctx)
                scheduledDataSyncSettings.add(settings)
            },
            networkAvailability = networkAvailability,
            validationRetryDelaysMs = validationRetryDelaysMs
        )
    }

    private fun successResult() = BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
        uploadedCount = 10,
        importedCount = 5,
        conflictsResolved = 2,
        skippedCount = 1,
        duration = 1000,
        uploadResult = null,
        importResult = null
    )

    @Test
    fun `test automatic sync is triggered once an emrgi bearer is stored`() = runBlocking {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"

        coVerify(exactly = 1, timeout = 2000) {
            bidirectionalSyncUseCase(
                maxUploadBatchSize = 100,
                maxDownloadLimit = 1000,
                conflictStrategy = ImportBatteryDataUseCase.ConflictStrategy.KEEP_NEWER,
                syncDirection = BidirectionalSyncUseCase.SyncDirection.BOTH
            )
        }
    }

    @Test
    fun `test a Firebase user with no stored bearer (eg a 403 not-a-member exchange) never triggers sync`() =
        runBlocking {
            // Firebase authenticated the user, but the emrgi exchange was rejected (403) or
            // never ran: no bearer ever lands in TokenStore, so automatic sync - which would
            // make a readings request - must never fire.
            appStateManager.initialize()
            delay(150)

            coVerify(exactly = 0) {
                bidirectionalSyncUseCase(any(), any(), any(), any())
            }
        }

    @Test
    fun `test sync only runs once per session even if the bearer is refreshed`() = runBlocking {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        tokenFlow.value = "refreshed-emrgi-bearer-token"
        delay(150)

        coVerify(exactly = 1) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test sync handles failure gracefully`() = runBlocking {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
            BidirectionalSyncUseCase.BidirectionalSyncResult.Failure("Network error")

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"

        coVerify(exactly = 1, timeout = 2000) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test manual sync uses correct parameters`() = runBlocking {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
            BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
                uploadedCount = 5,
                importedCount = 3,
                conflictsResolved = 1,
                skippedCount = 0,
                duration = 500,
                uploadResult = null,
                importResult = null
            )

        val result = appStateManager.manualSync()

        assert(result is BidirectionalSyncUseCase.BidirectionalSyncResult.Success)
        val successResult = result as BidirectionalSyncUseCase.BidirectionalSyncResult.Success
        assertEquals(5, successResult.uploadedCount)
        assertEquals(3, successResult.importedCount)
        assertEquals(1, successResult.conflictsResolved)

        coVerify(exactly = 1) {
            bidirectionalSyncUseCase(
                maxUploadBatchSize = 100,
                maxDownloadLimit = 1000,
                conflictStrategy = ImportBatteryDataUseCase.ConflictStrategy.KEEP_NEWER,
                syncDirection = BidirectionalSyncUseCase.SyncDirection.BOTH
            )
        }
    }

    @Test
    fun `test no stored bearer does not trigger sync`() = runBlocking {
        appStateManager.initialize()
        delay(150)

        coVerify(exactly = 0) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test clearing the bearer after a sync allows a new sync on the next sign-in`() = runBlocking {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        tokenFlow.value = null
        delay(100)
        tokenFlow.value = "new-emrgi-bearer-token"

        coVerify(exactly = 2, timeout = 2000) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    // ------------------------------------------------------------ Pending settings writes (A5)

    @Test
    fun `test retryPendingWrites runs on emrgi sign-in before the first automatic sync`() =
        runBlocking {
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

            coVerifyOrder {
                appSettingsRepository.retryPendingWrites()
                bidirectionalSyncUseCase(any(), any(), any(), any())
            }
        }

    @Test
    fun `test retryPendingWrites is not repeated when the bearer is refreshed`() = runBlocking {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        tokenFlow.value = "refreshed-emrgi-bearer-token"
        delay(150)

        coVerify(exactly = 1) { appSettingsRepository.retryPendingWrites() }
    }

    // ------------------------------------------------------------ DataSyncWorker scheduling (A4)

    @Test
    fun `test DataSyncWorker is scheduled once an emrgi bearer is stored`() = runBlocking {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        // Scheduled exactly once, with the app context
        assertEquals(1, scheduledDataSyncContexts.size)
        assertEquals(context, scheduledDataSyncContexts.single())
    }

    @Test
    fun `test DataSyncWorker is scheduled with the member's own sync settings, not a default`() =
        runBlocking {
            val memberSettings = SyncSettings(
                autoSyncEnabled = true,
                syncOnWifiOnly = true,
                syncInterval = SyncInterval.DAILY
            )
            coEvery { getSyncSettingsUseCase() } returns Result.success(memberSettings)
            every { getSyncSettingsUseCase.observe() } returns flowOf(memberSettings)
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
            delay(50)

            assertEquals(listOf(memberSettings), scheduledDataSyncSettings)
        }

    // ---------------------------------------------- Reschedule on a later fetch (A5, round 10 item 3)

    @Test
    fun `test DataSyncWorker is rescheduled when the fetched sync settings differ from the initial default`() =
        runBlocking {
            // The one-shot getter (an empty cache) returns defaults immediately; the real
            // document - fetched in the background - lands afterward via observe() and differs.
            val fetchedSettings = SyncSettings(autoSyncEnabled = false, syncInterval = SyncInterval.HOURLY)
            every { getSyncSettingsUseCase.observe() } returns flowOf(SyncSettings(), fetchedSettings)
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
            delay(50)

            assertEquals(
                listOf(SyncSettings(), fetchedSettings),
                scheduledDataSyncSettings,
                "scheduled once with the initial default, again once the fetched settings differ"
            )
        }

    @Test
    fun `test DataSyncWorker is not rescheduled when the observed settings never change`() =
        runBlocking {
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
            delay(50)

            assertEquals(listOf(SyncSettings()), scheduledDataSyncSettings)
        }

    @Test
    fun `test DataSyncWorker scheduling is not repeated when the bearer is refreshed`() =
        runBlocking {
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

            tokenFlow.value = "refreshed-emrgi-bearer-token"
            delay(150)

            assertEquals(1, scheduledDataSyncContexts.size)
        }

    @Test
    fun `test DataSyncWorker is not scheduled without a stored bearer`() = runBlocking {
        appStateManager.initialize()
        delay(150)

        assertTrue(scheduledDataSyncContexts.isEmpty())
    }

    // ------------------------------------------------------------ Validate-before-first-sync (A18)

    @Test
    fun `test cold start with a stored bearer makes no sync request until GET slash me resolves`() = runBlocking {
        val meGate = CompletableDeferred<Unit>()
        var meRequested = false
        val meEngine = MockEngine { request ->
            meRequested = true
            meGate.await()
            respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()
        val manager = buildAppStateManager(meEngine)

        manager.initialize()
        tokenFlow.value = "stored-bearer"

        withTimeout(2000) { while (!meRequested) delay(5) }
        delay(100)
        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        meGate.complete(Unit)
        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
    }

    @Test
    fun `test a 503 from GET slash me defers sync and keeps the bearer`() = runBlocking {
        val meEngine = MockEngine { respond(content = "", status = HttpStatusCode.ServiceUnavailable) }
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()
        val manager = buildAppStateManager(meEngine)

        manager.initialize()
        tokenFlow.value = "stored-bearer"
        delay(200)

        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        assertEquals("stored-bearer", tokenFlow.value, "a transient /me failure must never clear the bearer")
    }

    @Test
    fun `test a 401 from GET slash me clears the bearer and signs out of Firebase with no ViewModel alive`() =
        runBlocking {
            val meEngine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }
            val manager = buildAppStateManager(meEngine)

            // No AuthViewModel (or anything else) exists anywhere in this test; AppStateManager
            // is the only thing that could possibly react to the 401, proving its handler
            // doesn't depend on one being alive.
            manager.initialize()
            tokenFlow.value = "stale-bearer"

            coVerify(exactly = 1, timeout = 2000) { authRepository.signOut() }
            assertNull(tokenFlow.value, "a 401 must clear the stored bearer")
            coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        }

    @Test
    fun `test the stored bearer is validated via GET slash me only once per process`() = runBlocking {
        var meRequestCount = 0
        val meEngine = MockEngine { request ->
            meRequestCount += 1
            respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()
        val manager = buildAppStateManager(meEngine)

        manager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        tokenFlow.value = null
        delay(100)
        tokenFlow.value = "new-emrgi-bearer-token"
        coVerify(exactly = 2, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        assertEquals(1, meRequestCount, "the stored bearer is validated via GET /api/v1/me only once per process")
    }

    // ------------------------------------------- Transient /me failure retries (round 4 item 1)

    @Test
    fun `test a transient slash me failure retries validation and schedules sync once it succeeds`() = runBlocking {
        var meRequestCount = 0
        val meEngine = MockEngine {
            meRequestCount += 1
            if (meRequestCount == 1) {
                respond(content = "", status = HttpStatusCode.ServiceUnavailable)
            } else {
                respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
        }
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()
        // A short backoff (rather than the 30s production default) is enough on its own to
        // prove the retry loop itself works; the connectivity-triggered early retry is covered
        // by the next test.
        val manager = buildAppStateManager(meEngine, validationRetryDelaysMs = listOf(20L))

        manager.initialize()
        tokenFlow.value = "stored-bearer"

        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        assertEquals(2, meRequestCount, "the first (failed) attempt and the retry that succeeded")
    }

    @Test
    fun `test connectivity returning retries validation immediately instead of waiting out the backoff`() = runBlocking {
        var meRequestCount = 0
        val meEngine = MockEngine {
            meRequestCount += 1
            if (meRequestCount == 1) {
                respond(content = "", status = HttpStatusCode.ServiceUnavailable)
            } else {
                respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
        }
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()
        val networkRestored = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val networkAvailability = object : NetworkAvailability {
            override val events: Flow<Unit> = networkRestored
        }
        // A long backoff proves the retry below is driven by the connectivity signal, not by
        // the delay elapsing on its own.
        val manager = buildAppStateManager(meEngine, networkAvailability = networkAvailability, validationRetryDelaysMs = listOf(60_000L))

        manager.initialize()
        tokenFlow.value = "stored-bearer"
        withTimeout(2000) { while (meRequestCount < 1) delay(5) }
        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        // Wait for validateBearerWithRetry() to actually be subscribed to networkRestored
        // (rather than still awaiting the first /me response) before emitting, or - with no
        // replay - the signal would be lost on a collector that subscribes afterwards.
        withTimeout(2000) { while (networkRestored.subscriptionCount.value == 0) delay(5) }
        networkRestored.emit(Unit)

        coVerify(exactly = 1, timeout = 2000) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        assertEquals(2, meRequestCount)
    }
}
