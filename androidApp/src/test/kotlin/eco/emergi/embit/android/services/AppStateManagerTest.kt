package eco.emergi.embit.android.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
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
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
 * Most tests here run under [runBlocking] with a real dispatcher (not a virtual-time test
 * dispatcher): [EmrgiSessionRepository.restoreSession] makes a real `MockEngine` HTTP round
 * trip on every sign-in, which (per `EmrgiApiClientConcurrencyTest`) hops onto a real
 * background dispatcher rather than being virtual-time-controlled by default, so a
 * `StandardTestDispatcher`'s `advanceUntilIdle()` cannot reliably drain it there; `coVerify(
 * timeout = ...)` polls in real time instead. The retry/backoff tests are the exception: they
 * bind the `MockEngine`'s own request dispatch to the same `StandardTestDispatcher` the manager
 * uses (see `buildVirtualTimeAppStateManager`), which *does* make them fully virtual-time
 * controlled, so they run under [runTest] with no real-time waits at all (EMBIT-A18 round 5
 * item 3).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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
    // Every AppStateManager built by buildAppStateManager() below, so teardown() can shut each
    // one down: AppStateManager.initialize() starts coroutines that, left running past the end
    // of a test method, can go on to touch a mock a later test has since reconfigured or
    // cleared via clearAllMocks(), intermittently failing an unrelated, later test (EMBIT-A18
    // round 6 item 1). Tracked separately by dispatcher kind: a real-dispatcher manager's
    // cancellation must be awaited (shutdownAndJoin) to actually close that race, which is safe
    // to do since it resumes promptly; a virtual-time manager's cancellation must NOT be
    // awaited, since nothing will ever drive its since-finished runTest's own testScheduler
    // again to let that resumption run - but it is also harmless to leave merely requested
    // (shutdown), since that same dead scheduler can never touch a mock either way.
    private val createdRealManagers = mutableListOf<AppStateManager>()
    private val createdVirtualManagers = mutableListOf<AppStateManager>()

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
        createdRealManagers.clear()
        createdVirtualManagers.clear()
        coEvery { getSyncSettingsUseCase() } returns Result.success(SyncSettings())
        // Mirrors the one-shot stub above by default, so a test that doesn't care about the
        // observe()-driven reschedule (round 10 item 3) never sees an extra scheduleDataSync call.
        every { getSyncSettingsUseCase.observe() } returns flowOf(SyncSettings())
        coEvery { appSettingsRepository.retryPendingWrites() } returns Result.success(Unit)

        appStateManager = buildAppStateManager(defaultMeEngine())
    }

    @After
    fun teardown() = runBlocking {
        // Shut down every manager this test built before clearing mocks, so none of their
        // background coroutines can go on to observe a mock a later test has since
        // reconfigured or cleared. Real-dispatcher managers are actually awaited (see
        // createdRealManagers' declaration for why that's both necessary and safe); virtual-time
        // ones are merely cancelled (awaiting them could hang forever).
        createdRealManagers.forEach { it.shutdownAndJoin() }
        createdVirtualManagers.forEach { it.shutdown() }
        clearAllMocks()
    }

    /** Always accepts the bearer, so tests that don't care about the validation step itself can ignore it. */
    private fun defaultMeEngine(): HttpClientEngine = MockEngine {
        respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
    }

    /**
     * Models the Android registration-time artifact this guards against: the device is already
     * online, so `events` emits the moment it is first collected and never again - not a
     * genuine lost-then-regained transition. A named top-level class (rather than an object
     * expression inline in a test) keeps the generated class name short enough for the
     * filesystem once nested under a long backtick-named test function (round 5 item 1).
     */
    private class ImmediatelyOnlineNetworkAvailability : NetworkAvailability {
        override val events: Flow<Unit> = flow { emit(Unit) }
    }

    /** As above: a named top-level class, not an inline object expression, for the same reason. */
    private class SharedFlowNetworkAvailability(shared: MutableSharedFlow<Unit>) : NetworkAvailability {
        override val events: Flow<Unit> = shared
    }

    /** Never emits, so tests that don't care about the connectivity-triggered retry can ignore it. */
    private fun noNetworkAvailability(): NetworkAvailability = object : NetworkAvailability {
        override val events: Flow<Unit> = MutableSharedFlow()
    }

    private fun buildAppStateManager(
        engine: HttpClientEngine,
        networkAvailability: NetworkAvailability = noNetworkAvailability(),
        validationRetryDelaysMs: List<Long> = listOf(30_000L, 120_000L, 600_000L),
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        maxValidationAttempts: Int = 1000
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
            dispatcher = dispatcher,
            scheduleDataSync = { ctx, settings ->
                scheduledDataSyncContexts.add(ctx)
                scheduledDataSyncSettings.add(settings)
            },
            networkAvailability = networkAvailability,
            validationRetryDelaysMs = validationRetryDelaysMs,
            maxValidationAttempts = maxValidationAttempts
        ).also {
            if (dispatcher === Dispatchers.Default) createdRealManagers.add(it) else createdVirtualManagers.add(it)
        }
    }

    /**
     * Builds a [MockEngine] whose request dispatch runs on [dispatcher] rather than
     * `Dispatchers.IO`, so a [TestScope.buildVirtualTimeAppStateManager] test can drive both the
     * HTTP round trip and the backoff `delay()` calls deterministically via the same
     * [kotlinx.coroutines.test.TestCoroutineScheduler] (EMBIT-A18 round 5 item 3; same technique
     * as `EmrgiAppSettingsRepositoryTest`, card EMBIT-A21).
     */
    private fun virtualTimeEngine(
        dispatcher: CoroutineDispatcher,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    ): HttpClientEngine = MockEngine(
        MockEngineConfig().apply {
            addHandler(handler)
            this.dispatcher = dispatcher
        }
    )

    /**
     * Like [buildAppStateManager], but binds both the manager's own dispatcher and the
     * [MockEngine]'s request dispatch to this [TestScope]'s [TestScope.testScheduler] via the
     * same [StandardTestDispatcher], so [advanceTimeBy]/[advanceUntilIdle]/[runCurrent] drive the
     * whole retry sequence - no real-time `delay()`/`coVerify(timeout = ...)` needed (EMBIT-A18
     * round 5 item 3).
     */
    private fun TestScope.buildVirtualTimeAppStateManager(
        meHandler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        networkAvailability: NetworkAvailability = noNetworkAvailability(),
        validationRetryDelaysMs: List<Long> = listOf(30_000L, 120_000L, 600_000L),
        maxValidationAttempts: Int = 1000
    ): AppStateManager {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return buildAppStateManager(
            engine = virtualTimeEngine(dispatcher, meHandler),
            networkAvailability = networkAvailability,
            validationRetryDelaysMs = validationRetryDelaysMs,
            dispatcher = dispatcher,
            maxValidationAttempts = maxValidationAttempts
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
    //
    // These run on runTest virtual time with an injected StandardTestDispatcher shared by the
    // manager and the MockEngine's own request dispatch (buildVirtualTimeAppStateManager), so
    // the backoff delays are driven by advanceTimeBy/advanceUntilIdle/runCurrent rather than
    // real-time delay()/coVerify(timeout = ...) (EMBIT-A18 round 5 item 3).

    @Test
    fun `test a transient slash me failure retries validation and schedules sync once it succeeds`() =
        runTest {
            var meRequestCount = 0
            val manager = buildVirtualTimeAppStateManager(
                meHandler = {
                    meRequestCount += 1
                    if (meRequestCount == 1) {
                        respond(content = "", status = HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
                    }
                },
                validationRetryDelaysMs = listOf(30_000L)
            )
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            manager.initialize()
            tokenFlow.value = "stored-bearer"
            advanceUntilIdle()

            assertEquals(2, meRequestCount, "the first (failed) attempt and the retry that succeeded")
            coVerify(exactly = 1) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        }

    @Test
    fun `test connectivity returning retries validation immediately instead of waiting out the backoff`() = runTest {
        var meRequestCount = 0
        val networkRestored = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val networkAvailability = object : NetworkAvailability {
            override val events: Flow<Unit> = networkRestored
        }
        // A long backoff proves the retry below is driven by the connectivity signal, not by
        // the delay elapsing on its own.
        val manager = buildVirtualTimeAppStateManager(
            meHandler = {
                meRequestCount += 1
                if (meRequestCount == 1) {
                    respond(content = "", status = HttpStatusCode.ServiceUnavailable)
                } else {
                    respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
                }
            },
            networkAvailability = networkAvailability,
            validationRetryDelaysMs = listOf(60_000L)
        )
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        manager.initialize()
        tokenFlow.value = "stored-bearer"
        // runCurrent(), not advanceUntilIdle(): the latter would also fast-forward straight
        // through the 60s backoff itself, which is exactly what this test must not let happen
        // before the connectivity signal below.
        runCurrent()

        assertEquals(1, meRequestCount)
        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }

        networkRestored.emit(Unit)
        advanceUntilIdle()

        assertEquals(2, meRequestCount)
        coVerify(exactly = 1) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
    }

    // ------------------------------------- Registration-time artifact / bounded retries (round 5 item 1)

    @Test
    fun `test an already-online fake does not shorten the backoff`() = runTest {
        var meRequestCount = 0
        val manager = buildVirtualTimeAppStateManager(
            meHandler = {
                meRequestCount += 1
                respond(content = "", status = HttpStatusCode.ServiceUnavailable)
            },
            networkAvailability = ImmediatelyOnlineNetworkAvailability(),
            validationRetryDelaysMs = listOf(30_000L, 30_000L, 30_000L)
        )

        manager.initialize()
        tokenFlow.value = "stored-bearer"
        runCurrent()
        assertEquals(1, meRequestCount)

        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(1, meRequestCount, "the registration-time artifact must not shorten the 30s backoff")

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, meRequestCount)
    }

    // --------------------------------------- Real AndroidNetworkAvailability wiring (round 6 item 1)

    /**
     * Regression test for the round 6 item 1 bug: with the real [AndroidNetworkAvailability]
     * wired in (rather than the hand-written fakes above), a connectivity transition that was
     * never preceded by an `onLost` - exactly what a cold start that begins offline sees - must
     * still wake up [AppStateManager.validateBearerWithRetry] immediately rather than being
     * swallowed by a `hasBeenUnavailable` gate that never got armed.
     */
    @Test
    fun `test connectivity returning with no prior onLost still wakes validation before the backoff elapses`() =
        runTest {
            var meRequestCount = 0
            val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
            val connectivityManager = mockk<ConnectivityManager> {
                every { registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs
                // An offline cold start: no prior onLost is possible, matching this test's own name.
                every { activeNetwork } returns null
            }
            val networkContext = mockk<Context> {
                every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
            }
            val manager = buildVirtualTimeAppStateManager(
                meHandler = {
                    meRequestCount += 1
                    if (meRequestCount == 1) {
                        respond(content = "", status = HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
                    }
                },
                networkAvailability = AndroidNetworkAvailability(networkContext),
                validationRetryDelaysMs = listOf(30_000L)
            )
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            manager.initialize()
            tokenFlow.value = "stored-bearer"
            runCurrent()
            assertEquals(1, meRequestCount, "the first attempt fails and starts the 30s backoff")

            advanceTimeBy(5_000)
            runCurrent()
            // Connectivity returns at ~5s virtual time; this device never saw onLost (it may
            // never have had a network to lose while offline at cold start).
            callbackSlot.captured.onAvailable(mockk<Network>())
            advanceUntilIdle()

            assertEquals(
                2,
                meRequestCount,
                "connectivity returning without a prior onLost must still wake validation immediately, not at the 30s backoff"
            )
            coVerify(exactly = 1) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        }

    @Test
    fun `test bearer validation gives up after maxValidationAttempts instead of retrying forever`() = runTest {
        var meRequestCount = 0
        val manager = buildVirtualTimeAppStateManager(
            meHandler = {
                meRequestCount += 1
                respond(content = "", status = HttpStatusCode.ServiceUnavailable)
            },
            validationRetryDelaysMs = listOf(10L),
            maxValidationAttempts = 3
        )

        manager.initialize()
        tokenFlow.value = "stored-bearer"
        // Hangs if the retry loop were an uncapped while(true) instead of bounded by
        // maxValidationAttempts, since every attempt here fails.
        advanceUntilIdle()

        assertEquals(3, meRequestCount, "must stop retrying once maxValidationAttempts is exhausted")
        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
    }

    // ----------------------------------------------------------------------------- (EMBIT-A22)

    @Test
    fun `test the production default max validation attempts is 50, not the old 1000`() = runTest {
        var meRequestCount = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = virtualTimeEngine(dispatcher) {
            meRequestCount += 1
            respond(content = "", status = HttpStatusCode.ServiceUnavailable)
        }
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = signedOutSignal
        )
        // maxValidationAttempts is intentionally omitted below, exercising AppStateManager's own
        // default directly rather than a value this test file chooses to forward.
        val manager = AppStateManager(
            context = context,
            tokenStore = tokenStore,
            bidirectionalSyncUseCase = bidirectionalSyncUseCase,
            getSyncSettingsUseCase = getSyncSettingsUseCase,
            appSettingsRepository = appSettingsRepository,
            sessionRepository = EmrgiSessionRepository(apiClient, tokenStore),
            authRepository = authRepository,
            signedOutSignal = signedOutSignal,
            bearerValidationGate = BearerValidationGate(),
            dispatcher = dispatcher,
            scheduleDataSync = { _, _ -> },
            networkAvailability = noNetworkAvailability(),
            validationRetryDelaysMs = listOf(1L)
        )
        createdVirtualManagers.add(manager)

        manager.initialize()
        tokenFlow.value = "stored-bearer"
        // Hangs if the production default were still the old uncapped-in-practice 1000.
        advanceUntilIdle()

        assertEquals(50, meRequestCount, "the production-sane default attempt cap must be 50")
        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
    }

    @Test
    fun `test registration SecurityException keeps the backoff path working`() =
        runTest {
            val throwingConnectivityManager = mockk<ConnectivityManager> {
                every { activeNetwork } returns null
                every { registerDefaultNetworkCallback(any()) } throws SecurityException("no ACCESS_NETWORK_STATE")
            }
            val throwingContext = mockk<Context> {
                every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns throwingConnectivityManager
            }
            var meRequestCount = 0
            val manager = buildVirtualTimeAppStateManager(
                meHandler = {
                    meRequestCount += 1
                    if (meRequestCount == 1) {
                        respond(content = "", status = HttpStatusCode.ServiceUnavailable)
                    } else {
                        respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
                    }
                },
                // Constructing this must not throw, even though registration itself fails.
                networkAvailability = AndroidNetworkAvailability(throwingContext),
                validationRetryDelaysMs = listOf(30_000L)
            )
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            manager.initialize()
            tokenFlow.value = "stored-bearer"
            advanceUntilIdle()

            assertEquals(
                2,
                meRequestCount,
                "backoff-paced retries alone (no connectivity callback available) must still succeed"
            )
            coVerify(exactly = 1) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        }

    @Test
    fun `test wakeup collector subscribes before first restoreSession call`() =
        runBlocking {
            val sharedEvents = MutableSharedFlow<Unit>()
            val networkAvailability = SharedFlowNetworkAvailability(sharedEvents)
            var subscriptionCountAtFirstRequest = -1
            val meEngine = MockEngine {
                subscriptionCountAtFirstRequest = sharedEvents.subscriptionCount.value
                respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            // Dispatchers.Default: a real, multi-threaded dispatcher, so the wake-up collector's
            // launch() can genuinely race with this coroutine proceeding to restoreSession() if
            // it isn't started with CoroutineStart.UNDISPATCHED.
            val manager = buildAppStateManager(meEngine, networkAvailability = networkAvailability, dispatcher = Dispatchers.Default)

            manager.initialize()
            tokenFlow.value = "stored-bearer"

            withTimeout(2000) { while (subscriptionCountAtFirstRequest == -1) delay(5) }

            assertEquals(
                1,
                subscriptionCountAtFirstRequest,
                "the wake-up collector must already be subscribed by the time the first restoreSession call fires"
            )
        }
}
