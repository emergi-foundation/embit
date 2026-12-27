package eco.emergi.embit.android.services

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import eco.emergi.embit.data.emrgi.BearerValidationGate
import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.ICrashReporter
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/**
 * Unit tests for [DataSyncWorker].
 *
 * Verifies the periodic worker shares [BearerValidationGate] with [AppStateManager]: it must
 * never run [BidirectionalSyncUseCase] (i.e. make a readings request) against a bearer that
 * `GET /api/v1/me` has not yet confirmed this process, even though [IAuthRepository.isSignedIn]
 * alone would say yes (EMBIT-A18 round 4 item 2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DataSyncWorkerTest {

    private lateinit var context: Context
    private lateinit var bidirectionalSyncUseCase: BidirectionalSyncUseCase
    private lateinit var getSyncSettingsUseCase: GetSyncSettingsUseCase
    private lateinit var authRepository: IAuthRepository
    private lateinit var emrgiAnalytics: EmrgiAnalytics
    private lateinit var crashReporter: ICrashReporter
    private lateinit var bearerValidationGate: BearerValidationGate

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        bidirectionalSyncUseCase = mockk()
        getSyncSettingsUseCase = mockk()
        authRepository = mockk {
            coEvery { isSignedIn() } returns true
        }
        emrgiAnalytics = mockk(relaxed = true)
        crashReporter = mockk(relaxed = true)
        bearerValidationGate = BearerValidationGate()

        coEvery { getSyncSettingsUseCase() } returns Result.success(SyncSettings(syncOnWifiOnly = false))
    }

    private fun buildWorker(): DataSyncWorker =
        TestListenableWorkerBuilder<DataSyncWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker = DataSyncWorker(
                    appContext = appContext,
                    workerParams = workerParameters,
                    bidirectionalSyncUseCase = bidirectionalSyncUseCase,
                    getSyncSettingsUseCase = getSyncSettingsUseCase,
                    authRepository = authRepository,
                    emrgiAnalytics = emrgiAnalytics,
                    crashReporter = crashReporter,
                    bearerValidationGate = bearerValidationGate
                )
            })
            .build()

    private fun successResult() = BidirectionalSyncUseCase.BidirectionalSyncResult.Success(
        uploadedCount = 1,
        importedCount = 0,
        conflictsResolved = 0,
        skippedCount = 0,
        duration = 10,
        uploadResult = null,
        importResult = null
    )

    @Test
    fun `worker fires with a stored bearer but no validated slash me yet makes no readings request`() = runBlocking {
        // bearerValidationGate was never marked validated - models a cold start where the
        // periodic worker runs before (or while) AppStateManager's own restoreSession() check
        // is still pending or has failed.
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()
        val worker = buildWorker()

        val result = worker.doWork()

        assertTrue(result is ListenableWorker.Result.Retry, "expected a retry, got $result")
        coVerify(exactly = 0) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
    }

    @Test
    fun `worker runs the sync once the bearer has been validated via GET slash me`() = runBlocking {
        bearerValidationGate.markValidated()
        coEvery { bidirectionalSyncUseCase(any(), any(), any(), any()) } returns successResult()
        val worker = buildWorker()

        val result = worker.doWork()

        assertTrue(result is ListenableWorker.Result.Success, "expected success, got $result")
        coVerify(exactly = 1) { bidirectionalSyncUseCase(any(), any(), any(), any()) }
    }
}
