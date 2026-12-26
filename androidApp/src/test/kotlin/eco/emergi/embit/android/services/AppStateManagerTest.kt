package eco.emergi.embit.android.services

import android.content.Context
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.SyncInterval
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.domain.usecases.sync.ImportBatteryDataUseCase
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.TokenStore
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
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
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppStateManagerTest {

    // Shared with AppStateManager's internal scope so initialize()'s background sync runs on the
    // same virtual clock as the test and can be driven deterministically with advanceUntilIdle().
    private val testDispatcher = StandardTestDispatcher()

    private lateinit var context: Context
    private lateinit var tokenFlow: MutableStateFlow<String?>
    private lateinit var tokenStore: TokenStore
    private lateinit var sessionRepository: EmrgiSessionRepository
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
        }
        sessionRepository = mockk()
        bidirectionalSyncUseCase = mockk()
        getSyncSettingsUseCase = mockk()
        appSettingsRepository = mockk()
        authRepository = mockk(relaxed = true)
        // A real signal (not a mock) so a test can emit() straight into AppStateManager's own
        // collector with no AuthViewModel involved at all.
        signedOutSignal = DefaultSignedOutSignal()
        scheduledDataSyncContexts.clear()
        scheduledDataSyncSettings.clear()
        coEvery { getSyncSettingsUseCase() } returns Result.success(SyncSettings())
        // Mirrors the one-shot stub above by default, so a test that doesn't care about the
        // observe()-driven reschedule (round 10 item 3) never sees an extra scheduleDataSync call.
        every { getSyncSettingsUseCase.observe() } returns flowOf(SyncSettings())
        coEvery { appSettingsRepository.retryPendingWrites() } returns Result.success(Unit)
        // Default: the stored bearer is confirmed good against GET /api/v1/me (EMBIT-A18);
        // tests below override this to exercise the gating itself.
        coEvery { sessionRepository.restoreSession() } returns AuthState.SignedIn
        coEvery { authRepository.signOut() } returns Result.success(Unit)

        appStateManager = AppStateManager(
            context = context,
            tokenStore = tokenStore,
            sessionRepository = sessionRepository,
            bidirectionalSyncUseCase = bidirectionalSyncUseCase,
            getSyncSettingsUseCase = getSyncSettingsUseCase,
            appSettingsRepository = appSettingsRepository,
            authRepository = authRepository,
            signedOutSignal = signedOutSignal,
            dispatcher = testDispatcher,
            scheduleDataSync = { ctx, settings ->
                scheduledDataSyncContexts.add(ctx)
                scheduledDataSyncSettings.add(settings)
            }
        )
    }

    @After
    fun teardown() {
        clearAllMocks()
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
    fun `test automatic sync is triggered once an emrgi bearer is stored`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()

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
    fun `test a Firebase user with no stored bearer (eg a 403 not-a-member exchange) never triggers sync`() =
        runTest(testDispatcher) {
            // Firebase authenticated the user, but the emrgi exchange was rejected (403) or
            // never ran: no bearer ever lands in TokenStore, so automatic sync - which would
            // make a readings request - must never fire.
            appStateManager.initialize()
            testDispatcher.scheduler.advanceUntilIdle()

            coVerify(exactly = 0) {
                bidirectionalSyncUseCase(any(), any(), any(), any())
            }
        }

    @Test
    fun `test sync only runs once per session even if the bearer is refreshed`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()
        tokenFlow.value = "refreshed-emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test sync handles failure gracefully`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
            BidirectionalSyncUseCase.BidirectionalSyncResult.Failure("Network error")

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test manual sync uses correct parameters`() = runTest(testDispatcher) {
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
    fun `test no stored bearer does not trigger sync`() = runTest(testDispatcher) {
        appStateManager.initialize()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 0) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test clearing the bearer after a sync allows a new sync on the next sign-in`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()
        tokenFlow.value = null
        testDispatcher.scheduler.advanceUntilIdle()
        tokenFlow.value = "new-emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 2) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    // ------------------------------------------------------------ Pending settings writes (A5)

    @Test
    fun `test retryPendingWrites runs on emrgi sign-in before the first automatic sync`() =
        runTest(testDispatcher) {
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            testDispatcher.scheduler.advanceUntilIdle()

            coVerifyOrder {
                appSettingsRepository.retryPendingWrites()
                bidirectionalSyncUseCase(any(), any(), any(), any())
            }
        }

    @Test
    fun `test retryPendingWrites is not repeated when the bearer is refreshed`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()
        tokenFlow.value = "refreshed-emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { appSettingsRepository.retryPendingWrites() }
    }

    // ------------------------------------------------------------ DataSyncWorker scheduling (A4)

    @Test
    fun `test DataSyncWorker is scheduled once an emrgi bearer is stored`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "emrgi-bearer-token"
        testDispatcher.scheduler.advanceUntilIdle()

        // Scheduled exactly once, with the app context
        assertEquals(1, scheduledDataSyncContexts.size)
        assertEquals(context, scheduledDataSyncContexts.single())
    }

    @Test
    fun `test DataSyncWorker is scheduled with the member's own sync settings, not a default`() =
        runTest(testDispatcher) {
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
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(listOf(memberSettings), scheduledDataSyncSettings)
        }

    // ---------------------------------------------- Reschedule on a later fetch (A5, round 10 item 3)

    @Test
    fun `test DataSyncWorker is rescheduled when the fetched sync settings differ from the initial default`() =
        runTest(testDispatcher) {
            // The one-shot getter (an empty cache) returns defaults immediately; the real
            // document - fetched in the background - lands afterward via observe() and differs.
            val fetchedSettings = SyncSettings(autoSyncEnabled = false, syncInterval = SyncInterval.HOURLY)
            every { getSyncSettingsUseCase.observe() } returns flowOf(SyncSettings(), fetchedSettings)
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(
                listOf(SyncSettings(), fetchedSettings),
                scheduledDataSyncSettings,
                "scheduled once with the initial default, again once the fetched settings differ"
            )
        }

    @Test
    fun `test DataSyncWorker is not rescheduled when the observed settings never change`() =
        runTest(testDispatcher) {
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(listOf(SyncSettings()), scheduledDataSyncSettings)
        }

    @Test
    fun `test DataSyncWorker scheduling is not repeated when the bearer is refreshed`() =
        runTest(testDispatcher) {
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

            appStateManager.initialize()
            tokenFlow.value = "emrgi-bearer-token"
            testDispatcher.scheduler.advanceUntilIdle()
            tokenFlow.value = "refreshed-emrgi-bearer-token"
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(1, scheduledDataSyncContexts.size)
        }

    @Test
    fun `test DataSyncWorker is not scheduled without a stored bearer`() = runTest(testDispatcher) {
        appStateManager.initialize()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(scheduledDataSyncContexts.isEmpty())
    }

    // -------------------------------------- Validate the bearer before the first sync (A18/A2)

    @Test
    fun `test restoreSession runs before the first automatic sync`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "stored-bearer-from-disk"
        testDispatcher.scheduler.advanceUntilIdle()

        coVerifyOrder {
            sessionRepository.restoreSession()
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test a stored bearer that GET slash me rejects never triggers a sync`() = runTest(testDispatcher) {
        coEvery { sessionRepository.restoreSession() } returns AuthState.Unauthenticated

        appStateManager.initialize()
        tokenFlow.value = "revoked-bearer-from-disk"
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        coVerify(exactly = 0) { appSettingsRepository.retryPendingWrites() }
    }

    @Test
    fun `test a transient restoreSession failure skips sync for this bearer-presence event`() =
        runTest(testDispatcher) {
            // A network error or 5xx on GET /api/v1/me (EmrgiSessionRepository.restoreSession
            // returns null) is not evidence the bearer was rejected; it must simply not be
            // treated as good enough to sync yet either.
            coEvery { sessionRepository.restoreSession() } returns null

            appStateManager.initialize()
            tokenFlow.value = "stored-bearer-from-disk"
            testDispatcher.scheduler.advanceUntilIdle()

            coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
        }

    @Test
    fun `test a verified bearer still triggers exactly one sync`() = runTest(testDispatcher) {
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()

        appStateManager.initialize()
        tokenFlow.value = "stored-bearer-from-disk"
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
    }

    // ------------------------------- App-scoped Firebase sign-out on a 401 (A18, no ViewModel)

    @Test
    fun `test the signed-out signal signs out of Firebase with no ViewModel involved`() =
        runTest(testDispatcher) {
            appStateManager.initialize()

            // Drives the app-scoped handler directly: no AuthViewModel exists anywhere in
            // this test, yet the Firebase sign-out must still happen.
            signedOutSignal.emit()
            testDispatcher.scheduler.advanceUntilIdle()

            coVerify(exactly = 1) { authRepository.signOut() }
        }

    @Test
    fun `test a signal emitted before initialize is still handled (replay-safe)`() =
        runTest(testDispatcher) {
            // The signal can race app startup; initialize() must not miss a 401 that fired
            // just before it started collecting.
            signedOutSignal.emit()

            appStateManager.initialize()
            testDispatcher.scheduler.advanceUntilIdle()

            coVerify(exactly = 1) { authRepository.signOut() }
        }
}
