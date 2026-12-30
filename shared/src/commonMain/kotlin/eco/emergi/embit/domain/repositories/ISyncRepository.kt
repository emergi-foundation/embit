package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.*
import kotlinx.coroutines.flow.Flow

/**
 * Repository interface for syncing battery data to the cloud.
 * Implementations handle data synchronization with backend services like Firestore.
 */
interface ISyncRepository {
    /**
     * Sync unsynchronized battery readings to the cloud
     *
     * @param readings List of battery readings to sync
     * @return Result indicating success or failure with details
     */
    suspend fun syncBatteryReadings(readings: List<SyncableBatteryReading>): SyncResult

    /**
     * Observe sync status as a Flow
     * Emits updates when sync operations occur
     *
     * @return Flow of sync status updates
     */
    fun observeSyncStatus(): Flow<SyncStatus>

    /**
     * Get the current sync status
     *
     * @return Current sync status
     */
    suspend fun getSyncStatus(): SyncStatus

    /**
     * Get battery readings from the cloud for the current user.
     * Useful for restoring data on a new device.
     *
     * Bounded-run restore contract: a single call imports **at most [limit] readings**, not the
     * whole backlog - [limit] is a per-run cap, not a request size. A call may page internally
     * (one or more server pages) to fill that cap, and the restore cursor is persisted after
     * *every* page, not just at the end of the run, so a run that stops early (hitting [limit],
     * or a transient failure) leaves the cursor at the last page that completed. The next call
     * resumes from that persisted cursor rather than restarting, so a backlog larger than [limit]
     * is restored across multiple calls (e.g. one per worker invocation). Once the backend
     * reports no further page (`next_since == null`), the persisted cursor is cleared so a later
     * restore (e.g. after [deleteAllSyncedData]) starts over from [startTimestamp] again.
     *
     * @param startTimestamp Start of time range (inclusive)
     * @param endTimestamp End of time range (inclusive)
     * @param limit Maximum number of readings to import in this call (the per-run cap described
     * above), not a hint for the server's own page size
     * @param onPageFetched Called with each page as it is fetched, before advancing the restore
     * cursor past that page. A failure result (including one from a failing local insert inside
     * the callback) stops paging immediately and leaves the persisted cursor at the last page
     * for which this callback succeeded, so the next restore run re-fetches from there.
     * @return List of syncable battery readings imported by this call (at most [limit])
     */
    suspend fun fetchBatteryReadings(
        startTimestamp: Long,
        endTimestamp: Long,
        limit: Int = 1000,
        onPageFetched: suspend (List<SyncableBatteryReading>) -> Result<Unit> = { Result.success(Unit) }
    ): Result<List<SyncableBatteryReading>>

    /**
     * Register or update device information in the cloud
     *
     * @param deviceInfo Device information to register
     * @return Result indicating success or failure
     */
    suspend fun registerDevice(deviceInfo: DeviceInfo): Result<Unit>

    /**
     * Update the FCM push token for this device. If the device is already registered, this
     * PATCHes it to the backend immediately; otherwise the token is cached locally and sent
     * along with the next [registerDevice] call once the device has a backend id.
     *
     * @param token The new FCM registration token
     * @return Result indicating success or failure
     */
    suspend fun updateFcmToken(token: String): Result<Unit>

    /**
     * Get all devices registered for the current user
     *
     * @return List of device information
     */
    suspend fun getUserDevices(): Result<List<DeviceInfo>>

    /**
     * Delete all synced data for the current user
     * WARNING: This is a destructive operation
     *
     * @return Result indicating success or failure
     */
    suspend fun deleteAllSyncedData(): Result<Unit>

    /**
     * Get the count of readings pending sync
     *
     * @return Number of readings waiting to be synced
     */
    suspend fun getPendingSyncCount(): Int

    /**
     * Mark readings as synced in the local database
     *
     * @param clientUuids List of reading client UUIDs that were successfully synced
     * @param syncTimestamp Timestamp when sync occurred
     * @return Result indicating success or failure
     */
    suspend fun markReadingsAsSynced(clientUuids: List<String>, syncTimestamp: Long): Result<Unit>

    /**
     * Check if the repository is properly initialized and authenticated
     *
     * @return true if ready to sync, false otherwise
     */
    suspend fun isReadyToSync(): Boolean
}
