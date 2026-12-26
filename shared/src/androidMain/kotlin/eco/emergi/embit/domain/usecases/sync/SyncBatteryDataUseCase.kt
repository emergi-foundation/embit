package eco.emergi.embit.domain.usecases.sync

import android.content.Context
import android.os.Build
import eco.emergi.embit.domain.models.DeviceInfo
import eco.emergi.embit.domain.models.SyncResult
import eco.emergi.embit.domain.models.SyncableBatteryReading
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.IBatteryRepository
import eco.emergi.embit.domain.repositories.ISyncRepository
import eco.emergi.embit.platform.DeviceIdentity

/**
 * Use case for syncing battery data to the cloud.
 * Android-specific implementation with device info collection.
 */
class SyncBatteryDataUseCase(
    private val syncRepository: ISyncRepository,
    private val batteryRepository: IBatteryRepository,
    private val authRepository: IAuthRepository,
    private val context: Context,
    private val deviceIdentity: DeviceIdentity,
    private val appSettingsRepository: IAppSettingsRepository
) {
    /**
     * Sync unsynced battery readings to the cloud
     *
     * @param maxBatchSize Maximum number of readings to sync in one operation
     * @return SyncResult indicating success or failure
     */
    suspend operator fun invoke(maxBatchSize: Int = 100): SyncResult {
        // Retry any settings write that couldn't reach the server when it was made (offline or
        // local-only mode), at the start of every sync run.
        appSettingsRepository.retryPendingWrites()

        // Check if user is authenticated
        if (!syncRepository.isReadyToSync()) {
            return SyncResult.Failure("User not authenticated")
        }

        val currentUser = authRepository.getCurrentUser()
            ?: return SyncResult.Failure("No current user")

        try {
            // Register/update device info
            registerDevice()

            // Get unsynced readings from local database
            val readingsResult = batteryRepository.getUnsyncedReadings(limit = maxBatchSize)
            val readings = readingsResult.getOrNull() ?: emptyList()

            if (readings.isEmpty()) {
                return SyncResult.Success(0, System.currentTimeMillis())
            }

            // Convert to syncable readings
            val deviceId = getDeviceId()
            val syncableReadings = readings.map { reading ->
                SyncableBatteryReading.fromBatteryReading(
                    reading = reading,
                    userId = currentUser.uid,
                    deviceId = deviceId
                )
            }

            // Sync to cloud
            val syncResult = syncRepository.syncBatteryReadings(syncableReadings)

            // If sync was successful, mark readings as synced
            if (syncResult is SyncResult.Success) {
                val clientUuids = readings.map { it.clientUuid }
                batteryRepository.markReadingsAsSynced(
                    clientUuids = clientUuids,
                    syncTimestamp = syncResult.timestamp
                )
            }

            return syncResult
        } catch (e: Exception) {
            return SyncResult.Failure("Sync failed: ${e.message}")
        }
    }

    /**
     * Register the current device with the sync service
     */
    private suspend fun registerDevice() {
        val deviceInfo = DeviceInfo(
            deviceId = getDeviceId(),
            deviceName = getDeviceName(),
            deviceModel = Build.MODEL ?: UNKNOWN_DEVICE_MODEL,
            osVersion = "Android ${Build.VERSION.RELEASE}",
            appVersion = getAppVersion(),
            lastActiveTimestamp = System.currentTimeMillis(),
            manufacturer = Build.MANUFACTURER ?: UNKNOWN_DEVICE_MODEL
        )

        syncRepository.registerDevice(deviceInfo)
    }

    /**
     * Get the stable, persisted per-install device identifier (UUIDv4).
     */
    private fun getDeviceId(): String = deviceIdentity.getOrCreateDeviceId()

    /**
     * Get a user-friendly device name.
     *
     * [Build.MANUFACTURER] and [Build.MODEL] are declared non-null in the Android SDK, but can
     * actually be null in test environments (no Robolectric shadow), so they must be read as
     * nullable here to avoid an NPE when registering the device.
     */
    private fun getDeviceName(): String {
        val manufacturer: String? = Build.MANUFACTURER
        val model: String? = Build.MODEL
        if (model == null) return manufacturer ?: UNKNOWN_DEVICE_MODEL
        if (manufacturer == null || model.startsWith(manufacturer)) return model
        return "$manufacturer $model"
    }

    /**
     * Get the current app version
     */
    private fun getAppVersion(): String {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            packageInfo.versionName ?: "Unknown"
        } catch (e: Exception) {
            "Unknown"
        }
    }

    private companion object {
        const val UNKNOWN_DEVICE_MODEL = "Unknown"
    }
}
