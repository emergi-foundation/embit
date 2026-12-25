package eco.emergi.embit.android.services

import android.content.Context
import androidx.work.*
import eco.emergi.embit.domain.models.SyncInterval
import eco.emergi.embit.domain.models.SyncSettings
import java.util.concurrent.TimeUnit

/**
 * Scheduler for data synchronization WorkManager tasks.
 */
object DataSyncScheduler {

    /**
     * Schedule periodic data synchronization from the member's sync settings: the interval
     * selects the repeat period, [SyncSettings.syncOnWifiOnly] selects [NetworkType.UNMETERED]
     * over [NetworkType.CONNECTED], and a disabled or [SyncInterval.MANUAL] setting cancels any
     * existing schedule instead of enqueuing one. Always scheduled as unique periodic work that
     * replaces whatever was scheduled before it.
     *
     * @param context Application context
     * @param settings Member's sync settings (defaults to the app default settings)
     */
    fun schedulePeriodicSync(context: Context, settings: SyncSettings = SyncSettings()) {
        if (!settings.autoSyncEnabled || settings.syncInterval == SyncInterval.MANUAL) {
            cancelPeriodicSync(context)
            return
        }

        val (repeatInterval, timeUnit) = when (settings.syncInterval) {
            SyncInterval.HOURLY -> Pair(1L, TimeUnit.HOURS)
            SyncInterval.DAILY -> Pair(24L, TimeUnit.HOURS)
            SyncInterval.REAL_TIME -> Pair(15L, TimeUnit.MINUTES) // Sync every 15 minutes for "real-time"
            SyncInterval.MANUAL -> return // Already handled above
        }

        val networkType = if (settings.syncOnWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .setRequiresBatteryNotLow(true) // Don't sync on low battery
            .build()

        val workRequest = PeriodicWorkRequestBuilder<DataSyncWorker>(
            repeatInterval = repeatInterval,
            repeatIntervalTimeUnit = timeUnit,
            flexTimeInterval = if (settings.syncInterval == SyncInterval.DAILY) 2 else 15, // Allow some flex time
            flexTimeIntervalUnit = if (settings.syncInterval == SyncInterval.DAILY) TimeUnit.HOURS else TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .addTag(DataSyncWorker.TAG)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()

        // enqueueUniquePeriodicWork + REPLACE both installs the new schedule and tears down
        // whatever was previously scheduled under this unique name.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            DataSyncWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.REPLACE,
            workRequest
        )
    }

    /**
     * Cancel periodic data synchronization
     */
    fun cancelPeriodicSync(context: Context) {
        WorkManager.getInstance(context)
            .cancelUniqueWork(DataSyncWorker.WORK_NAME)
    }

    /**
     * Check if periodic sync is scheduled
     */
    fun isSyncScheduled(context: Context): Boolean {
        val workInfos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(DataSyncWorker.WORK_NAME)
            .get()

        return workInfos.any {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
        }
    }

    /**
     * Run immediate sync (one-time work)
     * Useful for manual sync button
     */
    fun runImmediateSync(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val workRequest = OneTimeWorkRequestBuilder<DataSyncWorker>()
            .setConstraints(constraints)
            .addTag(DataSyncWorker.TAG)
            .build()

        WorkManager.getInstance(context).enqueue(workRequest)
    }

    /**
     * Get sync interval from minutes value
     */
    fun getSyncInterval(minutes: Int): SyncInterval {
        return when {
            minutes == 0 -> SyncInterval.MANUAL
            minutes < 60 -> SyncInterval.REAL_TIME
            minutes < 1440 -> SyncInterval.HOURLY
            else -> SyncInterval.DAILY
        }
    }
}
