package eco.emergi.embit.android.services

import android.content.Context
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import eco.emergi.embit.domain.models.SyncInterval
import eco.emergi.embit.domain.models.SyncSettings
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Unit tests for [DataSyncScheduler] against a real (Robolectric-hosted) [WorkManager] test
 * instance, verifying the constraints and periodicity derived from [SyncSettings] without ever
 * running [DataSyncWorker] itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DataSyncSchedulerTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    private fun enqueuedWorkInfo(): WorkInfo? =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(DataSyncWorker.WORK_NAME)
            .get()
            .firstOrNull { it.state == WorkInfo.State.ENQUEUED }

    @Test
    fun `hourly interval schedules a 1 hour periodic work`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = false, syncInterval = SyncInterval.HOURLY)
        )

        val info = assertNotNull(enqueuedWorkInfo())
        assertEquals(TimeUnit.HOURS.toMillis(1), info.periodicityInfo?.repeatIntervalMillis)
    }

    @Test
    fun `daily interval schedules a 24 hour periodic work`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = false, syncInterval = SyncInterval.DAILY)
        )

        val info = assertNotNull(enqueuedWorkInfo())
        assertEquals(TimeUnit.HOURS.toMillis(24), info.periodicityInfo?.repeatIntervalMillis)
    }

    @Test
    fun `wifi-only sync requires an unmetered network`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = true, syncInterval = SyncInterval.HOURLY)
        )

        val info = assertNotNull(enqueuedWorkInfo())
        assertEquals(NetworkType.UNMETERED, info.constraints.requiredNetworkType)
    }

    @Test
    fun `non wifi-only sync allows any connected network`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = false, syncInterval = SyncInterval.HOURLY)
        )

        val info = assertNotNull(enqueuedWorkInfo())
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
    }

    @Test
    fun `manual interval schedules no periodic work`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = false, syncInterval = SyncInterval.MANUAL)
        )

        assertNull(enqueuedWorkInfo())
    }

    @Test
    fun `auto-sync disabled schedules no periodic work regardless of interval`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = false, syncOnWifiOnly = false, syncInterval = SyncInterval.HOURLY)
        )

        assertNull(enqueuedWorkInfo())
    }

    @Test
    fun `disabling auto-sync after a schedule was enqueued cancels it`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = false, syncInterval = SyncInterval.HOURLY)
        )
        assertNotNull(enqueuedWorkInfo())

        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = false, syncOnWifiOnly = false, syncInterval = SyncInterval.HOURLY)
        )

        assertNull(enqueuedWorkInfo())
    }

    @Test
    fun `rescheduling replaces the prior schedule as unique work`() {
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = true, syncInterval = SyncInterval.HOURLY)
        )
        DataSyncScheduler.schedulePeriodicSync(
            context,
            SyncSettings(autoSyncEnabled = true, syncOnWifiOnly = false, syncInterval = SyncInterval.DAILY)
        )

        val enqueued = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(DataSyncWorker.WORK_NAME)
            .get()
            .filter { it.state == WorkInfo.State.ENQUEUED }

        assertEquals(1, enqueued.size)
        val info = enqueued.single()
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertEquals(TimeUnit.HOURS.toMillis(24), info.periodicityInfo?.repeatIntervalMillis)
    }
}
