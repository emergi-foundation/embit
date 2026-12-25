package eco.emergi.embit.android.services

import android.content.Context
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.SyncInterval
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.usecases.auth.ObserveAuthStateUseCase
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.domain.usecases.sync.ImportBatteryDataUseCase
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
 * - Automatic sync is triggered when user authenticates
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
    private lateinit var observeAuthStateUseCase: ObserveAuthStateUseCase
    private lateinit var bidirectionalSyncUseCase: BidirectionalSyncUseCase
    private lateinit var getSyncSettingsUseCase: GetSyncSettingsUseCase
    private lateinit var appStateManager: AppStateManager
    private val scheduledDataSyncContexts = mutableListOf<Context>()
    private val scheduledDataSyncSettings = mutableListOf<SyncSettings>()

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        observeAuthStateUseCase = mockk()
        bidirectionalSyncUseCase = mockk()
        getSyncSettingsUseCase = mockk()
        scheduledDataSyncContexts.clear()
        scheduledDataSyncSettings.clear()

        coEvery { getSyncSettingsUseCase() } returns Result.success(SyncSettings())

        appStateManager = AppStateManager(
            context = context,
            observeAuthStateUseCase = observeAuthStateUseCase,
            bidirectionalSyncUseCase = bidirectionalSyncUseCase,
            getSyncSettingsUseCase = getSyncSettingsUseCase,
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

    @Test
    fun `test automatic sync is triggered when user authenticates`() = runTest(testDispatcher) {
        // Given: User is authenticated
        val user = User(
            uid = "test-user-123",
            email = "test@example.com",
            displayName = "Test User",
            photoUrl = null
        )
        val authState = AuthState.Authenticated(user)

        coEvery { observeAuthStateUseCase() } returns flowOf(authState)
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
                BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
                    uploadedCount = 10,
                    importedCount = 5,
                    conflictsResolved = 2,
                    skippedCount = 1,
                    duration = 1000,
                    uploadResult = null,
                    importResult = null
                )

        // When: AppStateManager is initialized
        appStateManager.initialize()

        // Wait for the background sync coroutine to complete
        testDispatcher.scheduler.advanceUntilIdle()

        // Then: Sync should be triggered with correct parameters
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
    fun `test DataSyncWorker is scheduled when AuthState becomes signed in`() = runTest(testDispatcher) {
        // Given: User becomes authenticated (signed in)
        val user = User(
            uid = "test-user-123",
            email = "test@example.com",
            displayName = "Test User",
            photoUrl = null
        )
        val authState = AuthState.Authenticated(user)

        coEvery { observeAuthStateUseCase() } returns flowOf(authState)
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
                BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
                    uploadedCount = 0,
                    importedCount = 0,
                    conflictsResolved = 0,
                    skippedCount = 0,
                    duration = 0,
                    uploadResult = null,
                    importResult = null
                )

        // When: AppStateManager is initialized and observes the sign-in
        appStateManager.initialize()
        testDispatcher.scheduler.advanceUntilIdle()

        // Then: The periodic DataSyncWorker is scheduled exactly once, with the app context
        assertEquals(1, scheduledDataSyncContexts.size)
        assertEquals(context, scheduledDataSyncContexts.single())
    }

    @Test
    fun `test DataSyncWorker is scheduled with the member's own sync settings, not a default`() =
        runTest(testDispatcher) {
            val user = User(uid = "test-user-123", email = "test@example.com", displayName = "Test User", photoUrl = null)
            val authState = AuthState.Authenticated(user)
            val memberSettings = SyncSettings(
                autoSyncEnabled = true,
                syncOnWifiOnly = true,
                syncInterval = SyncInterval.DAILY
            )

            coEvery { observeAuthStateUseCase() } returns flowOf(authState)
            coEvery { getSyncSettingsUseCase() } returns Result.success(memberSettings)
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
                    BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
                        uploadedCount = 0,
                        importedCount = 0,
                        conflictsResolved = 0,
                        skippedCount = 0,
                        duration = 0,
                        uploadResult = null,
                        importResult = null
                    )

            appStateManager.initialize()
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(listOf(memberSettings), scheduledDataSyncSettings)
        }

    @Test
    fun `test DataSyncWorker scheduling is not repeated for a second sign-in in the same session`() =
        runTest(testDispatcher) {
            val user = User(uid = "test-user-123", email = "test@example.com", displayName = "Test User", photoUrl = null)
            val authState = AuthState.Authenticated(user)

            coEvery { observeAuthStateUseCase() } returns flowOf(authState, authState)
            coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
                    BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
                        uploadedCount = 0,
                        importedCount = 0,
                        conflictsResolved = 0,
                        skippedCount = 0,
                        duration = 0,
                        uploadResult = null,
                        importResult = null
                    )

            appStateManager.initialize()
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(1, scheduledDataSyncContexts.size)
        }

    @Test
    fun `test DataSyncWorker is not scheduled when the user is unauthenticated`() = runTest(testDispatcher) {
        coEvery { observeAuthStateUseCase() } returns flowOf(AuthState.Unauthenticated)

        appStateManager.initialize()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(scheduledDataSyncContexts.isEmpty())
    }

    @Test
    fun `test sync only runs once per session`() = runTest(testDispatcher) {
        // Given: User authenticates twice in same session
        val user = User(
            uid = "test-user-123",
            email = "test@example.com",
            displayName = "Test User",
            photoUrl = null
        )
        val authState = AuthState.Authenticated(user)

        coEvery { observeAuthStateUseCase() } returns flowOf(authState, authState)
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
                BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
                    uploadedCount = 10,
                    importedCount = 5,
                    conflictsResolved = 2,
                    skippedCount = 1,
                    duration = 1000,
                    uploadResult = null,
                    importResult = null
                )

        // When: AppStateManager is initialized
        appStateManager.initialize()

        // Wait for both auth state emissions to be processed
        testDispatcher.scheduler.advanceUntilIdle()

        // Then: Sync should only be triggered once
        coVerify(exactly = 1) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test sync handles failure gracefully`() = runTest(testDispatcher) {
        // Given: User is authenticated but sync fails
        val user = User(
            uid = "test-user-123",
            email = "test@example.com",
            displayName = "Test User",
            photoUrl = null
        )
        val authState = AuthState.Authenticated(user)

        coEvery { observeAuthStateUseCase() } returns flowOf(authState)
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns
                BidirectionalSyncUseCase.BidirectionalSyncResult.Failure("Network error")

        // When: AppStateManager is initialized
        appStateManager.initialize()

        // Wait for the background sync coroutine to complete
        testDispatcher.scheduler.advanceUntilIdle()

        // Then: Should not crash, just log error
        coVerify(exactly = 1) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test manual sync uses correct parameters`() = runTest(testDispatcher) {
        // Given: Sync is configured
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

        // When: Manual sync is triggered
        val result = appStateManager.manualSync()

        // Then: Should return success result
        assert(result is BidirectionalSyncUseCase.BidirectionalSyncResult.Success)
        val successResult = result as BidirectionalSyncUseCase.BidirectionalSyncResult.Success
        assertEquals(5, successResult.uploadedCount)
        assertEquals(3, successResult.importedCount)
        assertEquals(1, successResult.conflictsResolved)

        // Verify correct parameters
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
    fun `test unauthenticated state does not trigger sync`() = runTest(testDispatcher) {
        // Given: User is not authenticated
        val authState = AuthState.Unauthenticated

        coEvery { observeAuthStateUseCase() } returns flowOf(authState)

        // When: AppStateManager is initialized
        appStateManager.initialize()

        // Wait for the auth state collection to complete
        testDispatcher.scheduler.advanceUntilIdle()

        // Then: Sync should not be triggered
        coVerify(exactly = 0) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }

    @Test
    fun `test loading state does not trigger sync`() = runTest(testDispatcher) {
        // Given: Auth state is loading
        val authState = AuthState.Loading

        coEvery { observeAuthStateUseCase() } returns flowOf(authState)

        // When: AppStateManager is initialized
        appStateManager.initialize()

        // Wait for the auth state collection to complete
        testDispatcher.scheduler.advanceUntilIdle()

        // Then: Sync should not be triggered
        coVerify(exactly = 0) {
            bidirectionalSyncUseCase(any(), any(), any(), any())
        }
    }
}
